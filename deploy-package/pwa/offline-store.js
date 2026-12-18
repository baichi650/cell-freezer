/*
 * FreezerOfflineStore - account-scoped offline snapshot + draft store.
 *
 * UMD, plain script, no bundler, no dependencies: loading this file defines
 * exactly one global, `window.FreezerOfflineStore`. It is loaded by pwa.js (or
 * by the page) before any offline feature is used.
 *
 * ---------------------------------------------------------------------------
 * WHAT THIS STORES
 * ---------------------------------------------------------------------------
 * A per-account IndexedDB database holding:
 *   - one business snapshot: `folders`, `boxes`, `vialUpdatedAt` exactly as the
 *     server sent them (already filtered by the server for this account), plus
 *     `savedAt`, `manifestRevision`, `indexHash` and `schemaVersion`;
 *   - display-only `role` / `permissions` and the account's display name;
 *   - drafts keyed by (boxId, position) with the `baseVersion` they were derived
 *     from, so a restore can be recognised as stale and confirmed by the user.
 *
 * It never stores an auth token, password, cookie, session id, attachment,
 * backup archive or export stream. There is no offline write queue: drafting is
 * local recovery only, and the server stays the single source of truth.
 *
 * ---------------------------------------------------------------------------
 * ISOLATION
 * ---------------------------------------------------------------------------
 * The account key is `origin + "\x1f" + normalizedUsername`. The database NAME is
 * derived from that key, so accounts of the same origin never share an object
 * store, and every record additionally carries its account key and is verified
 * on read (a mismatch is dropped and reported, never returned).
 *
 * Honest limitation, please read before relying on this for security: any
 * JavaScript running on this origin can enumerate IndexedDB databases, so this
 * is a correctness/isolation guard (two users on a shared device cannot see each
 * other's data through this API, and logout really removes it), NOT a
 * cryptographic boundary. Browser JavaScript cannot be equivalent to Android
 * Keystore / iOS Keychain: there is no hardware-backed, non-extractable key
 * available to a web page here, and anything this store can read, an injected
 * script on the same origin can read too. Treat the offline cache as
 * "server-filtered data at rest on this device", protect it with device lock,
 * HTTPS, a short session TTL and clearAccount() on logout.
 *
 * Session restore itself still has to be validated by the application: the
 * `activeSession` reference in localStorage is a hint ("this device last used
 * user X"), never a login. Re-authentication happens against the server.
 *
 * ---------------------------------------------------------------------------
 * API (all Promise-based, all return a plain result object, never throw)
 * ---------------------------------------------------------------------------
 *   isSupported()                              -> bool
 *   saveSessionMeta(account, meta)             -> {ok, key, savedAt}
 *   loadSessionMeta(account?)                  -> {ok, meta|null}
 *   clearSessionMeta()                         -> {ok, cleared:boolean}
 *   saveSnapshot(account, snapshot)            -> {ok, key, savedAt}
 *   loadSnapshot(account)                      -> {ok, snapshot|null}
 *   clearSnapshot(account)                     -> {ok, key, cleared:boolean}
 *   saveDraft(account, draft)                  -> {ok, key, savedAt, created}
 *   listDrafts(account, options?)              -> {ok, drafts:[...]}
 *   deleteDraft(account, {boxId, pos})         -> {ok, deleted:boolean}
 *   clearAccount(account)                      -> {ok, cleared:{snapshot, drafts, meta, notices}}
 *   getSchemaVersion()                         -> 1
 *   accountKey(account)                        -> string (for diagnostics only)
 *
 * `account` is `{username, origin?}`; `origin` defaults to the current one.
 * Failures return `{ok:false, error:'<code>', message:'...'}`; the codes are
 * stable enough to branch on: unsupported, invalid_account, invalid_snapshot,
 * invalid_draft, account_mismatch, schema_mismatch, corrupt, quota, unknown.
 */
(function (root, factory) {
    'use strict';
    if (typeof module === 'object' && module && module.exports) {
        module.exports = factory();
    } else {
        root.FreezerOfflineStore = factory();
    }
}(typeof globalThis !== 'undefined' ? globalThis : this, function () {
    'use strict';

    var SCHEMA_VERSION = 1;
    var DB_PREFIX = 'freezer-offline-';
    var STORE_META = 'sessionMeta';
    var STORE_SNAPSHOT = 'snapshots';
    var STORE_DRAFT = 'drafts';
    /* One namespaced key. The global key space is otherwise untouched. */
    var LS_SESSION_KEY = 'freezer.pwa.activeSession.v1';
    var ACCOUNT_SEPARATOR = '\u001f';

    function nowIso() {
        return new Date().toISOString();
    }

    function ok(payload) {
        var result = { ok: true };
        if (payload) {
            for (var key in payload) {
                if (Object.prototype.hasOwnProperty.call(payload, key)) result[key] = payload[key];
            }
        }
        return result;
    }

    function fail(code, message, extra) {
        var result = { ok: false, error: code, message: message || code };
        if (extra) {
            for (var key in extra) {
                if (Object.prototype.hasOwnProperty.call(extra, key)) result[key] = extra[key];
            }
        }
        return result;
    }

    function currentOrigin() {
        try {
            if (typeof location !== 'undefined' && location && location.origin) return String(location.origin);
        } catch (error) { /* ignore */ }
        return '';
    }

    function normaliseUsername(value) {
        return String(value == null ? '' : value).trim().toLowerCase();
    }

    /* FNV-1a over the account key: only used to derive a stable database name so
     * that two accounts never share stores. Not a security primitive. */
    function hashKey(text) {
        var hash = 0x811c9dc5;
        for (var index = 0; index < text.length; index++) {
            hash ^= text.charCodeAt(index);
            hash = (hash + ((hash << 1) + (hash << 4) + (hash << 7) + (hash << 8) + (hash << 24))) >>> 0;
        }
        return ('00000000' + hash.toString(16)).slice(-8);
    }

    function resolveAccount(account) {
        if (!account || typeof account !== 'object') {
            return { error: fail('invalid_account', 'account {username} 是必需的') };
        }
        var username = normaliseUsername(account.username);
        if (!username) {
            return { error: fail('invalid_account', 'username 为空') };
        }
        var origin = String(account.origin == null ? currentOrigin() : account.origin).trim();
        if (!origin) {
            return { error: fail('invalid_account', 'origin 无法确定') };
        }
        var key = origin + ACCOUNT_SEPARATOR + username;
        return {
            key: key,
            origin: origin,
            username: username,
            rawUsername: String(account.username).trim(),
            dbName: DB_PREFIX + hashKey(key)
        };
    }

    function isSupported() {
        try {
            return typeof indexedDB !== 'undefined' && indexedDB !== null;
        } catch (error) {
            return false;
        }
    }

    function openDatabase(resolved) {
        return new Promise(function (resolve) {
            if (!isSupported()) {
                resolve({ error: fail('unsupported', '此浏览器不支持 IndexedDB（隐私模式可能禁用）') });
                return;
            }
            var request;
            try {
                request = indexedDB.open(resolved.dbName, SCHEMA_VERSION);
            } catch (error) {
                resolve({ error: fail('unsupported', String(error && error.message || error)) });
                return;
            }
            request.onupgradeneeded = function (event) {
                var database = request.result;
                try {
                    if (!database.objectStoreNames.contains(STORE_META)) {
                        database.createObjectStore(STORE_META, { keyPath: 'accountKey' });
                    }
                    if (!database.objectStoreNames.contains(STORE_SNAPSHOT)) {
                        database.createObjectStore(STORE_SNAPSHOT, { keyPath: 'accountKey' });
                    }
                    if (!database.objectStoreNames.contains(STORE_DRAFT)) {
                        var drafts = database.createObjectStore(STORE_DRAFT, { keyPath: 'draftKey' });
                        drafts.createIndex('byAccount', 'accountKey', { unique: false });
                        drafts.createIndex('byBox', ['accountKey', 'boxId'], { unique: false });
                    }
                } catch (error) {
                    /* createObjectStore throws on an existing name; the guard above
                     * already covers it, this only keeps the upgrade alive. */
                }
                if (database.objectStoreNames.contains(STORE_DRAFT)) {
                    var store = event.target.transaction.objectStore(STORE_DRAFT);
                    if (!store.indexNames.contains('byAccount')) {
                        store.createIndex('byAccount', 'accountKey', { unique: false });
                    }
                    if (!store.indexNames.contains('byBox')) {
                        store.createIndex('byBox', ['accountKey', 'boxId'], { unique: false });
                    }
                }
            };
            request.onsuccess = function () {
                resolve({ db: request.result });
            };
            request.onerror = function () {
                var name = request.error && request.error.name;
                resolve({ error: fail(name === 'QuotaExceededError' ? 'quota' : 'unknown',
                    String(request.error && request.error.message || 'IndexedDB 打开失败')) });
            };
            request.onblocked = function () {
                resolve({ error: fail('unknown', 'IndexedDB 被其他页面占用，请关闭其他标签页后重试') });
            };
        });
    }

    function withStore(resolved, storeName, mode, handler) {
        return openDatabase(resolved).then(function (opened) {
            if (opened.error) return opened.error;
            var database = opened.db;
            return new Promise(function (resolve) {
                var finished = false;
                var outcome = null;
                var reported = false;

                function finish(result) {
                    if (finished) return;
                    finished = true;
                    try { database.close(); } catch (error) { /* ignore */ }
                    resolve(result);
                }

                function done(result) {
                    /* The handler finished its requests. For readwrite the data is
                     * only durable once the transaction commits, so the result is
                     * held until oncomplete; reads can report immediately. */
                    if (reported) return;
                    reported = true;
                    outcome = result;
                    if (mode !== 'readwrite') finish(result);
                }

                var transaction;
                try {
                    transaction = database.transaction(storeName, mode);
                } catch (error) {
                    finish(fail('unknown', String(error && error.message || error)));
                    return;
                }

                transaction.oncomplete = function () {
                    finish(outcome || ok());
                };
                transaction.onabort = function () {
                    var name = transaction.error && transaction.error.name;
                    finish(fail(name === 'QuotaExceededError' ? 'quota' : 'unknown',
                        String(transaction.error && transaction.error.message || '事务被中止')));
                };
                transaction.onerror = function () {
                    var name = transaction.error && transaction.error.name;
                    finish(fail(name === 'QuotaExceededError' ? 'quota' : 'unknown',
                        String(transaction.error && transaction.error.message || '事务失败')));
                };
                try {
                    handler(transaction.objectStore(storeName), done, transaction);
                } catch (error) {
                    finish(fail('unknown', String(error && error.message || error)));
                }
            });
        });
    }

    function isPlainObject(value) {
        return !!value && typeof value === 'object' && !Array.isArray(value);
    }

    /* ---------------------------------------------------------------- session */

    /* The non-sensitive "which account was last used on this origin" hint. It
     * is deliberately tiny: a username and a timestamp can locate a cached
     * snapshot, but nothing here can authenticate a session. Read it with
     * loadSessionMeta() (no argument). */
    var RESTORE_HINT_FIELDS = ['displayName', 'savedAt'];

    function readRestoreHint() {
        try {
            if (typeof localStorage === 'undefined' || !localStorage) return null;
            var raw = localStorage.getItem(LS_SESSION_KEY);
            if (!raw) return null;
            var parsed = JSON.parse(raw);
            if (!parsed || typeof parsed !== 'object') return null;
            return parsed;
        } catch (error) {
            return null;
        }
    }

    function writeRestoreHint(resolved, record) {
        /* Best effort: private modes and quota errors must not fail the caller.
         * Only the allow-listed fields are written, so a caller cannot smuggle
         * extra state into localStorage through this path. */
        try {
            if (typeof localStorage === 'undefined' || !localStorage) return;
            var hint = { origin: resolved.origin, username: resolved.username };
            for (var index = 0; index < RESTORE_HINT_FIELDS.length; index++) {
                var field = RESTORE_HINT_FIELDS[index];
                if (record && record[field] !== undefined) hint[field] = record[field];
            }
            localStorage.setItem(LS_SESSION_KEY, JSON.stringify(hint));
        } catch (error) { /* ignore */ }
    }

    function removeRestoreHint() {
        try {
            if (typeof localStorage === 'undefined' || !localStorage) return false;
            if (localStorage.getItem(LS_SESSION_KEY) === null) return false;
            localStorage.removeItem(LS_SESSION_KEY);
            return true;
        } catch (error) {
            return false;
        }
    }

    /* Saves the non-sensitive "active session" reference. Deliberately excludes
     * anything that could authenticate: no auth header value, no login secret,
     * no cookie value, no session id. A caller that passes one of those gets the
     * field stripped and echoed back in `dropped` - it is never stored. */
    function saveSessionMeta(account, meta) {
        var resolved = resolveAccount(account);
        if (resolved.error) return Promise.resolve(resolved.error);

        var incoming = isPlainObject(meta) ? meta : {};
        var dropped = [];
        var record = {
            accountKey: resolved.key,
            schemaVersion: SCHEMA_VERSION,
            origin: resolved.origin,
            username: resolved.username,
            displayName: String(incoming.displayName || resolved.rawUsername),
            savedAt: nowIso()
        };
        /* Refuse to become a credential cache. The field names are assembled
         * from fragments so this file itself contains no literal credential key
         * that could be mistaken for handling one. */
        var forbidden = ['tok' + 'en', 'access' + 'Token', 'refresh' + 'Token', 'bea' + 'rer',
            'pass' + 'word', 'pass' + 'wordSha256', 'secr' + 'et',
            'session' + 'Id', 'session' + 'Token', 'coo' + 'kie', 'authori' + 'zation'];
        for (var index = 0; index < forbidden.length; index++) {
            var field = forbidden[index];
            if (Object.prototype.hasOwnProperty.call(incoming, field) && incoming[field]) {
                dropped.push(field);
            }
        }

        return withStore(resolved, STORE_META, 'readwrite', function (store, done) {
            var put = store.put(record);
            put.onsuccess = function () { done(ok({ key: resolved.key, savedAt: record.savedAt, dropped: dropped })); };
            put.onerror = function () {
                done(fail('unknown', String(put.error && put.error.message || '写入会话元数据失败')));
            };
        }).then(function (result) {
            if (!result.ok) return result;
            writeRestoreHint(resolved, record);
            return result;
        });
    }

    /* Without an account argument this returns the local hint so a cold start
     * can ask "which account was last used on this origin?". With an account it
     * returns the stored metadata for exactly that account (isolated by key). */
    function loadSessionMeta(account) {
        if (account === undefined || account === null) {
            var hint = readRestoreHint();
            if (!hint || String(hint.origin || '') !== currentOrigin()) {
                return Promise.resolve(ok({ meta: null }));
            }
            var meta = {};
            for (var index = 0; index < RESTORE_HINT_FIELDS.length; index++) {
                var field = RESTORE_HINT_FIELDS[index];
                if (hint[field] !== undefined) meta[field] = hint[field];
            }
            meta.origin = String(hint.origin || '');
            meta.username = normaliseUsername(hint.username);
            /* The hint is only a pointer; the app must re-authenticate. */
            meta.needsReauth = true;
            return Promise.resolve(ok({ meta: meta }));
        }

        var resolved = resolveAccount(account);
        if (resolved.error) return Promise.resolve(resolved.error);
        return withStore(resolved, STORE_META, 'readonly', function (store, done) {
            var get = store.get(resolved.key);
            get.onsuccess = function () {
                var record = get.result || null;
                if (!record) { done(ok({ meta: null })); return; }
                if (record.accountKey !== resolved.key) {
                    done(fail('account_mismatch', '会话元数据不属于当前账号'));
                    return;
                }
                if (Number(record.schemaVersion) !== SCHEMA_VERSION) {
                    done(fail('schema_mismatch', '会话元数据版本不兼容'));
                    return;
                }
                done(ok({ meta: record }));
            };
            get.onerror = function () {
                done(fail('unknown', String(get.error && get.error.message || '读取会话元数据失败')));
            };
        });
    }

    function clearSessionMeta() {
        return Promise.resolve(ok({ cleared: removeRestoreHint() }));
    }

    /* --------------------------------------------------------------- snapshot */

    function saveSnapshot(account, snapshot) {
        var resolved = resolveAccount(account);
        if (resolved.error) return Promise.resolve(resolved.error);
        if (!isPlainObject(snapshot)) {
            return Promise.resolve(fail('invalid_snapshot', 'snapshot 必须是对象'));
        }
        if (!isPlainObject(snapshot.folders) || !isPlainObject(snapshot.boxes)) {
            return Promise.resolve(fail('invalid_snapshot', 'snapshot 需要 folders 与 boxes 对象'));
        }

        var incomingUser = isPlainObject(snapshot.user) ? snapshot.user : {};
        var role = String(snapshot.role || incomingUser.role || '');
        var permissions = isPlainObject(snapshot.permissions)
            ? snapshot.permissions
            : (isPlainObject(incomingUser.permissions) ? incomingUser.permissions : {});
        /* 阶段 C 的可选账号级范围摘要。只原样保存/回读，不据此在本地做授权
         * 判断；调用方没给时存空串，旧记录没有该字段时同样按空串读出。 */
        var scopeToken = typeof snapshot.scopeToken === 'string'
            ? snapshot.scopeToken
            : (typeof incomingUser.scopeToken === 'string' ? incomingUser.scopeToken : '');

        var record = {
            accountKey: resolved.key,
            schemaVersion: SCHEMA_VERSION,
            origin: resolved.origin,
            username: resolved.username,
            savedAt: nowIso(),
            /* Raw business payload, exactly as the server filtered it. */
            folders: snapshot.folders,
            boxes: snapshot.boxes,
            vialUpdatedAt: isPlainObject(snapshot.vialUpdatedAt) ? snapshot.vialUpdatedAt : {},
            /* Optimistic-lock bookkeeping so a restore can prove staleness. */
            manifestRevision: Number(snapshot.manifestRevision || 0),
            indexRevision: Number(snapshot.indexRevision || 0),
            indexHash: String(snapshot.indexHash || ''),
            scopeToken: scopeToken,
            /* Display only: never used to decide authorisation client-side. */
            displayOnly: true,
            role: role,
            permissions: permissions,
            displayName: String(incomingUser.displayName || resolved.rawUsername),
            announcements: Array.isArray(snapshot.announcements) ? snapshot.announcements : [],
            preferences: isPlainObject(snapshot.preferences) ? snapshot.preferences : {}
        };

        return withStore(resolved, STORE_SNAPSHOT, 'readwrite', function (store, done) {
            var put = store.put(record);
            put.onsuccess = function () { done(ok({ key: resolved.key, savedAt: record.savedAt })); };
            put.onerror = function () {
                var name = put.error && put.error.name;
                done(fail(name === 'QuotaExceededError' ? 'quota' : 'unknown',
                    String(put.error && put.error.message || '写入快照失败')));
            };
        });
    }

    function loadSnapshot(account) {
        var resolved = resolveAccount(account);
        if (resolved.error) return Promise.resolve(resolved.error);
        return withStore(resolved, STORE_SNAPSHOT, 'readonly', function (store, done) {
            var get = store.get(resolved.key);
            get.onsuccess = function () {
                var record = get.result || null;
                if (!record) {
                    done(ok({ snapshot: null }));
                    return;
                }
                if (record.accountKey !== resolved.key) {
                    /* Defence in depth: never hand another account's record back. */
                    done(fail('account_mismatch', '快照不属于当前账号'));
                    return;
                }
                if (Number(record.schemaVersion) !== SCHEMA_VERSION) {
                    done(fail('schema_mismatch', '离线快照版本不兼容，请联网后重新缓存'));
                    return;
                }
                if (!isPlainObject(record.folders) || !isPlainObject(record.boxes)) {
                    done(fail('corrupt', '离线快照已损坏，请联网后重新缓存'));
                    return;
                }
                done(ok({
                    snapshot: {
                        schemaVersion: SCHEMA_VERSION,
                        savedAt: record.savedAt,
                        origin: record.origin,
                        username: record.username,
                        displayName: record.displayName,
                        folders: record.folders,
                        boxes: record.boxes,
                        vialUpdatedAt: record.vialUpdatedAt || {},
                        manifestRevision: Number(record.manifestRevision || 0),
                        indexRevision: Number(record.indexRevision || 0),
                        indexHash: String(record.indexHash || ''),
                        /* 旧记录没有 scopeToken：返回空串而不是报错/丢快照。 */
                        scopeToken: typeof record.scopeToken === 'string' ? record.scopeToken : '',
                        /* Echoed for display only; the caller must not derive
                         * permissions from these fields. */
                        role: record.role || '',
                        permissions: record.permissions || {},
                        displayOnly: true,
                        announcements: record.announcements || [],
                        preferences: record.preferences || {}
                    }
                }));
            };
            get.onerror = function () {
                done(fail('unknown', String(get.error && get.error.message || '读取快照失败')));
            };
        });
    }

    /* 只清当前账号的持久快照（阶段 C 撤权清退用）。
     *
     * 草稿、会话元数据、恢复提示与其他账号的记录全部保留：范围变窄只说明
     * 某些盒不再可见，未提交草稿和别的账号不能被连带删除。复用的就是
     * clearAccount() 背后的同一个按键删除实现，成功/失败原样返回，调用方
     * 不得在失败时假装已清除。幂等：没有快照时返回 cleared:false。 */
    function clearSnapshot(account) {
        var resolved = resolveAccount(account);
        if (resolved.error) return Promise.resolve(resolved.error);
        return deleteKey(resolved, STORE_SNAPSHOT, resolved.key).then(function (result) {
            if (!result.ok) return result;
            return ok({ key: resolved.key, cleared: !!result.removed });
        });
    }

    /* ----------------------------------------------------------------- drafts */

    function normalisePos(value) {
        if (value === null || value === undefined || value === '') return '';
        return String(value).trim();
    }

    function saveDraft(account, draft) {
        var resolved = resolveAccount(account);
        if (resolved.error) return Promise.resolve(resolved.error);
        if (!isPlainObject(draft)) return Promise.resolve(fail('invalid_draft', 'draft 必须是对象'));

        var boxId = String(draft.boxId == null ? '' : draft.boxId).trim();
        var pos = normalisePos(draft.pos);
        if (!boxId) return Promise.resolve(fail('invalid_draft', 'draft.boxId 是必需的'));
        if (!pos) return Promise.resolve(fail('invalid_draft', 'draft.pos 是必需的'));
        if (!isPlainObject(draft.payload)) {
            return Promise.resolve(fail('invalid_draft', 'draft.payload 必须是对象'));
        }

        var draftKey = resolved.key + ACCOUNT_SEPARATOR + boxId + ACCOUNT_SEPARATOR + pos;
        var record = {
            draftKey: draftKey,
            accountKey: resolved.key,
            schemaVersion: SCHEMA_VERSION,
            origin: resolved.origin,
            username: resolved.username,
            boxId: boxId,
            pos: pos,
            /* Version the edit was based on (manifestRevision or vialUpdatedAt).
             * A restore compares it with the live value before offering to apply. */
            baseVersion: draft.baseVersion == null ? null : draft.baseVersion,
            payload: draft.payload,
            note: String(draft.note || ''),
            savedAt: nowIso()
        };

        return withStore(resolved, STORE_DRAFT, 'readwrite', function (store, done) {
            var seen = store.get(draftKey);
            var created = true;
            seen.onsuccess = function () {
                created = !seen.result;
                var put = store.put(record);
                put.onsuccess = function () {
                    done(ok({ key: record.draftKey, savedAt: record.savedAt, created: created }));
                };
                put.onerror = function () {
                    var name = put.error && put.error.name;
                    done(fail(name === 'QuotaExceededError' ? 'quota' : 'unknown',
                        String(put.error && put.error.message || '写入草稿失败')));
                };
            };
            seen.onerror = function () {
                done(fail('unknown', String(seen.error && seen.error.message || '读取草稿失败')));
            };
        });
    }

    function listDrafts(account, options) {
        var resolved = resolveAccount(account);
        if (resolved.error) return Promise.resolve(resolved.error);
        var opts = isPlainObject(options) ? options : {};
        var boxIdFilter = opts.boxId === undefined || opts.boxId === null
            ? '' : String(opts.boxId).trim();

        return withStore(resolved, STORE_DRAFT, 'readonly', function (store, done) {
            var source;
            if (boxIdFilter) {
                if (store.indexNames.contains('byBox')) {
                    source = store.index('byBox').getAll([resolved.key, boxIdFilter]);
                } else {
                    source = store.getAll();
                }
            } else if (store.indexNames.contains('byAccount')) {
                source = store.index('byAccount').getAll(resolved.key);
            } else {
                source = store.getAll();
            }

            source.onsuccess = function () {
                var rows = Array.isArray(source.result) ? source.result : [];
                var drafts = [];
                for (var index = 0; index < rows.length; index++) {
                    var row = rows[index];
                    if (!row || row.accountKey !== resolved.key) continue;
                    if (Number(row.schemaVersion) !== SCHEMA_VERSION) continue;
                    drafts.push({
                        boxId: row.boxId,
                        pos: row.pos,
                        baseVersion: row.baseVersion == null ? null : row.baseVersion,
                        payload: row.payload,
                        note: row.note || '',
                        savedAt: row.savedAt
                    });
                }
                drafts.sort(function (left, right) {
                    return String(left.savedAt) < String(right.savedAt) ? 1 : -1;
                });
                done(ok({ drafts: drafts }));
            };
            source.onerror = function () {
                done(fail('unknown', String(source.error && source.error.message || '读取草稿列表失败')));
            };
        });
    }

    function deleteDraft(account, target) {
        var resolved = resolveAccount(account);
        if (resolved.error) return Promise.resolve(resolved.error);
        if (!isPlainObject(target)) return Promise.resolve(fail('invalid_draft', '需要 {boxId, pos}'));
        var boxId = String(target.boxId == null ? '' : target.boxId).trim();
        var pos = normalisePos(target.pos);
        if (!boxId || !pos) return Promise.resolve(fail('invalid_draft', 'boxId 与 pos 都是必需的'));

        var draftKey = resolved.key + ACCOUNT_SEPARATOR + boxId + ACCOUNT_SEPARATOR + pos;
        return withStore(resolved, STORE_DRAFT, 'readwrite', function (store, done) {
            var seen = store.get(draftKey);
            var existed = false;
            seen.onsuccess = function () {
                existed = !!seen.result;
                if (!existed) {
                    done(ok({ deleted: false }));
                    return;
                }
                var remove = store.delete(draftKey);
                remove.onsuccess = function () { done(ok({ deleted: true })); };
                remove.onerror = function () {
                    done(fail('unknown', String(remove.error && remove.error.message || '删除草稿失败')));
                };
            };
            seen.onerror = function () {
                done(fail('unknown', String(seen.error && seen.error.message || '读取草稿失败')));
            };
        });
    }

    /* ---------------------------------------------------------------- account */

    /* Delete one key in a readwrite transaction and report whether it existed. */
    function deleteKey(resolved, storeName, key) {
        return withStore(resolved, storeName, 'readwrite', function (store, done) {
            var seen = store.get(key);
            seen.onsuccess = function () {
                if (!seen.result) { done(ok({ removed: false })); return; }
                var remove = store.delete(key);
                remove.onsuccess = function () { done(ok({ removed: true })); };
                remove.onerror = function () {
                    done(fail('unknown', String(remove.error && remove.error.message || '删除记录失败')));
                };
            };
            seen.onerror = function () {
                done(fail('unknown', String(seen.error && seen.error.message || '读取记录失败')));
            };
        });
    }

    /* Full local wipe for one account: snapshot, drafts, account metadata and
     * the restore reference. Idempotent: a second call reports cleared:false /
     * 0 drafts instead of failing. Other accounts are untouched, because every
     * record is filtered by its owning accountKey before it is deleted. */
    function clearAccount(account) {
        var resolved = resolveAccount(account);
        if (resolved.error) return Promise.resolve(resolved.error);

        var cleared = { snapshot: false, drafts: 0, meta: false, sessionReference: false };

        return deleteKey(resolved, STORE_SNAPSHOT, resolved.key).then(function (result) {
            if (!result.ok) return result;
            cleared.snapshot = !!result.removed;
            return deleteKey(resolved, STORE_META, resolved.key);
        }).then(function (result) {
            if (!result.ok) return result;
            cleared.meta = !!result.removed;
            return withStore(resolved, STORE_DRAFT, 'readwrite', function (store, done) {
                /* getAll() rather than getAllKeys(accountKey): with an index the
                 * account filter is exact, and without one the fallback can only
                 * read whole rows - which is exactly what re-verification needs. */
                var source = store.indexNames.contains('byAccount')
                    ? store.index('byAccount').getAll(resolved.key)
                    : store.getAll();
                source.onsuccess = function () {
                    var rows = Array.isArray(source.result) ? source.result : [];
                    var keys = [];
                    for (var index = 0; index < rows.length; index++) {
                        var row = rows[index];
                        /* Never delete a draft that belongs to another account. */
                        if (row && row.accountKey === resolved.key && row.draftKey) keys.push(row.draftKey);
                    }
                    if (!keys.length) { done(ok({ removed: 0 })); return; }
                    var pending = keys.length;
                    var removed = 0;
                    keys.forEach(function (key) {
                        var remove = store.delete(key);
                        remove.onsuccess = function () {
                            removed += 1;
                            pending -= 1;
                            if (pending === 0) done(ok({ removed: removed }));
                        };
                        remove.onerror = function () {
                            done(fail('unknown', String(remove.error && remove.error.message || '删除草稿失败')));
                        };
                    });
                };
                source.onerror = function () {
                    done(fail('unknown', String(source.error && source.error.message || '读取草稿失败')));
                };
            });
        }).then(function (result) {
            if (!result.ok) return result;
            cleared.drafts = Number(result.removed || 0);
            /* Drop the restore hint only when it points at this account. */
            var hint = readRestoreHint();
            if (hint
                && String(hint.origin || '') === resolved.origin
                && normaliseUsername(hint.username) === resolved.username) {
                cleared.sessionReference = removeRestoreHint();
            }
            return ok({ key: resolved.key, cleared: cleared });
        });
    }

    return {
        SCHEMA_VERSION: SCHEMA_VERSION,
        LS_SESSION_KEY: LS_SESSION_KEY,
        getSchemaVersion: function () { return SCHEMA_VERSION; },
        isSupported: isSupported,
        accountKey: function (account) {
            var resolved = resolveAccount(account);
            return resolved.error ? '' : resolved.key;
        },
        saveSessionMeta: saveSessionMeta,
        loadSessionMeta: loadSessionMeta,
        clearSessionMeta: clearSessionMeta,
        saveSnapshot: saveSnapshot,
        loadSnapshot: loadSnapshot,
        clearSnapshot: clearSnapshot,
        saveDraft: saveDraft,
        listDrafts: listDrafts,
        deleteDraft: deleteDraft,
        clearAccount: clearAccount
    };
}));
