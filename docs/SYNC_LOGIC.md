# Freezer 同步逻辑（当前实现）

> 对应代码：`deploy-package/docker/freezer_app.py`（Docker/NAS 服务端）、`deploy-package/docker/freezer-web.html`（网页主入口；`freezer-mobile.html` 仅兼容跳转）、
> `deploy-package/mobile/`（移动端 SPA，打包进 Android APK）。
> 本文的版本、feed、令牌、读一致性与崩溃恢复描述按 **Docker/NAS 服务端源码**验证；Windows 独立版虽自带本机内置服务，
> 本轮未对其运行时做同步协议验收。网页/PWA 与移动 SPA 的客户端验收在本机 Chromium 和合成数据上进行。
> 最后一节列出尚未覆盖的边界与已知代价。

---

## 1. 一句话概览

服务端使用单实例的分片 JSON、索引与清单。库存多文件事务通过写入日志（journal）恢复。客户端每 15 秒做一次轻量探测，同授权范围优先拉增量，范围变化或增量无法覆盖时拉取授权全量快照。

- 权威版本：`manifest.json` 的 `revision` 单调递增，只有它能"提交"一次写入；变更流是派生数据，发布失败不回滚库存，但会留下可检测缺口。
- 变更流：每个提交版本一个**完整批次**（事件可为空），按整版裁剪；缺口、旧格式或越界游标一律要求全量回退。
- 盒级乐观锁：每个盒有独立的 `boxRev` + `contentHash`，单格/跨盒写入必须带期望值。
- 幂等：`commit`、`clear`、`batch` 支持可选的 `operationId`，服务端保留最近 500 条重放结果。
- 可见范围：`syncToken` 之外新增账号级 `scopeToken`；隐私变化走保守 `full` 回退，纯权限变化靠摘要识别。
- 崩溃恢复：多文件写入都有 journal，启动时收敛到**完整旧快照**或**完整新快照**，收敛不了就**阻塞写入**并返回 503。

---

## 2. 部署与角色

| 角色 | 说明 |
| --- | --- |
| Docker/NAS 服务端 | `deploy-package/docker/freezer_app.py` + `freezer_web_server.py`（headless），`ThreadingHTTPServer`，单实例挂载数据目录；本文协议行为与验收以这份源码为准 |
| Windows 独立版 | `deploy-package/windows/`，自带本机内置服务：本机模式 `127.0.0.1:8362`，数据目录 `%LOCALAPPDATA%\FreezerWebDAV\data`（历史路径名保留以兼容旧安装）；桌面源码与 Docker 服务器版分开维护，本轮**未**对 Windows 运行时做同步协议验收 |
| 存储 | `MountedFsStorage`：唯一库存源，本地目录/NAS 挂载点，写入用「临时文件 + rename」保证单文件原子性 |
| 网页 | `freezer-web.html` 主入口，同一份文件服务桌面/平板/手机，登录后直连同源 API；`freezer-mobile.html` 仅为兼容跳转 |
| 移动端 | `deploy-package/mobile/`，Capacitor 打包成 APK；资源来自 `http://localhost`，API 跨域访问局域网服务器（服务端已支持 CORS） |

> 本文第 2–6、8–11 节描述的是 Docker/NAS 服务端源码的真实行为与验收范围；Windows 独立版即使语义相同，
> 也不在本次证据内。第 7 节描述 Docker 提供的前端。

> **兼容边界**：库存源只有 `MountedFsStorage`（Docker/NAS 挂载目录或 Windows 本机目录）；远程客户端通过
> Freezer HTTP API 访问，Cloudflare Tunnel/服务器中转只转发该服务，不提供第二套库存。旧 `webdavReady`
> 仅在响应序列化边界作为 `storageReady` 的历史别名，不能用来选择存储后端。`%LOCALAPPDATA%\FreezerWebDAV`
> 数据根名保留以避免旧安装失联；历史 `backupLogs` 保持原结构可读，不迁移或重建真实库存。

数据目录结构：

```
<dataRoot>/
├── manifest.json                 # 提交点：revision / indexRevision / indexHash / datasetId
├── boxes_index.json              # 目录索引：folders / boxMeta（含盒摘要）/ deletedBoxes / announcements
├── boxes/<boxId>.json            # 每个盒一个分片：boxRev / contentHash / box / vialUpdatedAt
├── logs/
│   ├── cell_change_tail.json     # 审计日志（take/store/...）
│   ├── sync_tail.json            # 备份/同步日志
│   ├── change_feed.json          # 增量变更流：v2，每个提交版本一个完整批次（预算见 4.2）
│   ├── write_journal/<id>.json   # 未完成的多文件写入
│   └── write_blocked.json        # 写入阻塞标记（存在即拒绝写）
├── ops/commit_index.json         # operationId 重放表（最近 500 条）
├── attachments/<boxId>/<pos>/... # 附件二进制
└── locks/box_<token>.lock        # 进程级盒锁（启动时清理遗留）
```

---

## 3. 版本、哈希与令牌

### 3.1 全局版本

| 字段 | 位置 | 含义 |
| --- | --- | --- |
| `revision` | `manifest.json` | 全局提交版本，每次成功写入 +1 |
| `indexRevision` | `manifest.json` / 索引 | 索引对应的版本（正常等于 `revision`） |
| `indexHash` | `manifest.json` | 索引内容哈希（8 位十六进制），用于探测"索引是否变了" |
| `datasetId` | `manifest.json` | 数据集身份；manifest 首次缺该字段时由 `ensure_manifest_identity` 生成一次（16 字节 hex）。按源码，导入/恢复**保留**现有 id 而不是换新，客户端不能把"导入必换 id"当作丢弃缓存的依据；整库替换靠 `full` 事件/全量回退识别 |

### 3.2 盒级版本

分片里保存 `boxRev` 与 `contentHash`，索引 `boxMeta` 同步保存。`contentHash` 的计算：

```
sha256( stable_json( {boxId, box 去掉簿记字段, vialUpdatedAt} ) )[:8]
簿记字段 = boxRev / contentHash / updatedAt / sampleCount / emptyCount /
          capacity / attachmentCount / id
```

保存时还会剥掉"与盒名相同的 `nameEn`/`nameZh`"和"空的 `colLabels`/`rowLabels`"，避免客户端回显快照被误判成修改。

### 3.3 账号级令牌：`syncToken` 与 `scopeToken`

`/api/state/version`、`/api/bootstrap` 与成功的 `/api/changes` 都返回两个账号级令牌：

```
syncToken  = sha256("synctoken-v1", username, role, permissions, announcements,
                    admin ? (revision, indexHash)
                          : (该账号可见盒的摘要投影))[:32]
scopeToken = sha256(<scope 域分隔串，以源码为准>, username, role, datasetId,
                    admin ? 完整索引的目录/盒 ID 集合
                          : (permissions + _visible_scope 的目录/盒 ID 集合))[:32]
```

- `syncToken` 覆盖"这个账号能看到的内容"：可见盒的 `boxRev/contentHash`、可见目录元数据、公告。
  别人改私有盒不会让所有用户的令牌抖动。
- `scopeToken` 只绑定**身份与授权**：数据集、账号、role、有效 permissions、排序后的已授权目录/盒 ID。
  普通样本内容、盒名、`boxRev/contentHash`、公告都不参与，所以单格编辑或改名不会改变它。
- 两次空闲探针（其间无写入）必须返回相同的 `scopeToken`/`syncToken`。
- 管理员用完整索引身份集合；普通账号复用读接口的 `_visible_scope` 投影。
- 索引未迁移（`boxMeta` 没有摘要/名称，无法可靠投影）时，普通账号的 `scopeToken` 为空、
  `capabilities.accountScope=false`，客户端走旧路径；不伪造支持。
- 角色/权限变化可能**没有库存 revision**，两个令牌仍会变化；客户端必须靠令牌识别。
- 旧客户端不认 `scopeToken`：目录/盒隐私变化时服务端在该 revision 追加保守 `full`，旧端据此全量回退；
  纯 role/permissions 变化既没有 revision 也没有 `full`，旧端会漏到下一次全量（见第 9 节第 8 条）。
- 客户端以已完整应用的授权视图为比较基准。旧服务端没有令牌时可退回比较版本和索引哈希。

### 3.4 单格时间戳

正常分片带 `vialUpdatedAt: {pos: iso}`，每次写该格都会更新；增量接口把它随变更一起下发
（键为 `boxId::pos`），客户端据此做"远端更新、本地较旧"的提示与合并。

- `bootstrap` 仍返回扁平的 `{pos: iso}` 合并视图，键格式不变。
- 旧分片可能保存过**全库** `boxId::pos` 映射。服务端在组装授权视图时按同一可见范围过滤带前缀的键：
  仍可见盒的旧分片也不能把已不可见盒的时间戳带回来；admin 仍保留完整旧映射。
- 私有资产转移会重写被转移盒的分片，当前源码把逐格时间戳写成空（见第 9 节，待处理）。

---

## 4. 读路径：轻探针 → 增量 → 全量

```mermaid
sequenceDiagram
  participant C as 客户端
  participant S as 服务端
  C->>S: GET /api/state/version（每 15s，无变更时只有 2 次盘读）
  S-->>C: revision + indexHash + syncToken + scopeToken + datasetId + capabilities
  alt 读写交叠，两次读仍不稳定
    S-->>C: 503 retry（不返回混合视图）
  else 令牌/版本没变
    C->>C: 什么都不做
  else 令牌变了
    C->>S: GET /api/changes?since=<本地 revision>
    alt 服务端能证明这段区间完整
      S-->>C: boxes（只含变了的盒）+ deletedIds + revokedIds + folders + vialUpdatedAt + announcements + 新令牌
      C->>C: 合并到本地缓存
    else 需要重新同步（resync_required）
      C->>S: GET /api/bootstrap
      S-->>C: 全量快照（folders + boxesFull + vialUpdatedAt + announcements + 版本 + 令牌）
    end
  end
```

### 4.1 `/api/state/version`（轻探针）

返回：`ok`、`revision`、`indexRevision`、`indexHash`、`updatedAt`、`syncToken`、`scopeToken`、`datasetId`、
`protocolVersion`、`schemaVersion`、`capabilities`。

`capabilities` 只声明这份构建真实实现的能力：

`stateVersion`、`boxDetail`、`cellCommit`、`cellBatch`、`boxSave`、`indexSummary`（manifest `schemaVersion` 达到索引摘要版本）、
`changesFeed`、`changeTimestamps`、`idempotentWrites`、`writeJournal`、`perAccountSyncToken`、`completeChangesFeed`、
`accountScope`（本次响应真的给出可投影的 `scopeToken` 时为 true）。

- 正常路径只读 manifest + 索引，**不读盒分片**；无变更时固定 **2 次读、0 次写**。
- 读前记录写入代数，组装前后校验；一次有限重读仍不稳定 → `503 {ok:false, reason:"retry"}`，绝不返回"新清单 + 旧索引"。
- 已有库的 manifest/index 缺失、JSON/IO 损坏或 revision/hash 不匹配 → `503` 可诊断失败，不再返回成功的空索引/空令牌；
  只有**真正空库**（无 manifest、index、分片、journal）返回 revision 0。健康路径仍只读 2 次元数据。

### 4.2 `/api/changes?since=<rev>`

变更流文件是 `logs/change_feed.json`（schema `freezer-change-feed-v2`），**每个提交版本一个完整批次**：

- 批次 `events` 可以为空——"这个 revision 没有盒/目录事件"是完整记录，不等同于"没有记录"；
  缺批次或批次无效才是缺口。
- 单版本事件上限 **2000**；超过时整版降级为 `[{"kind":"full"}]`，绝不把一个 revision 切开。
- 全局预算 **5000 个计费点**：每个批次计 `max(1, 事件数)`，因此可以保留 5000 个空批次或
  5000 条事件。超预算时从最旧开始**整版丢弃**并推进 `truncatedThrough`。
- v1/旧格式 feed 没有可信覆盖：只要 `since < revision` 就要求全量，不能把旧格式当成空批次。

只读 `rev > since` 的批次和这些盒的分片。成功返回：`boxes`（完整盒负载，仅变化的盒）、`deletedIds`、
`revokedIds`（保留字段，当前实现恒为空）、`folders`（目录摘要）、`vialUpdatedAt`（键 `boxId::pos`）、
`announcements`（公告属于同一提交索引，公告-only 保存也必须能从增量看到）、`manifestRevision`、
`indexRevision`、`indexHash`、`datasetId`、`syncToken`、`scopeToken`、`minAvailableRevision`。

以下情况返回 `ok:false, reason:"resync_required"`（仍是 200，客户端必须全量）：

- `since` 为负或晚于当前 revision（`cursor_ahead`）；
- `since` 早于 `truncatedThrough`（`truncated`）；
- `(since, revision]` 中任一 revision 缺批次或批次无效（`missing_revision` / `corrupt_batch`，只校验首尾不够）；
- 区间内出现 `kind:"full"`（导入、私有转移、整库替换、隐私撤回等）；
- 变化盒的分片读不出（`Changed shard unreadable`）；
- 读取跨越写入、无法证明一致（`read_unstable`）；
- 普通账号的区间含删盒但无法证明它曾可见（`delete_scope_unknown`）。

可见性过滤在返回前完成：不可见的盒不出现在 `boxes`，其内容与时间戳都不下发；公告是全局数据。
`scopeToken` 与探针/全量使用同一投影，目录权限变化即使没有盒事件也能被客户端发现。

### 4.3 `/api/bootstrap`（全量快照）

返回 `folders`、`boxesFull`（每个盒含 `id/boxRev/contentHash/vials/...`）、`vialUpdatedAt`、`announcements`、
`manifestRevision`、`indexRevision`、`indexHash`、`datasetId`、`syncToken`、`scopeToken`、`preferences`。

- `vialUpdatedAt` 只合并**本次账号可读盒**的时间戳；占位/撤权盒不参与。旧分片里的 `boxId::pos`
  前缀键还要再按可见范围过滤（见 3.4），因此仍可见盒的旧分片也不能带回别的盒的时间戳。
- 读取跨越写入、两次都装不出稳定视图 → `503 {ok:false, reason:"retry"}`。
- 代价与盒数线性：500 盒实测约 **502 次读、0 次写，p50 382 ms**；只在首次登录、`resync_required`
  或本地 `datasetId` 与服务端不一致时使用。

### 4.4 `/api/boxes` / `/api/boxes/<id>` / `/api/folders` / `/api/search`

- 索引已迁移时，列表类只用 `boxMeta` 摘要，不打开分片；未迁移则回退读取分片。不可见的盒/目录直接不返回或退化为占位。
- 单盒详情返回 `box` + `boxMeta`（版本/哈希）+ `boxVialUpdatedAt` + `manifest`，供单格编辑做乐观锁。
- 对当前账号不可见的盒，详情返回 **404**（与"不存在"同样的响应，不暴露存在性）；读取不稳定 → `503 retry`。
- 搜索同样做可见性投影，不返回私有盒内容。

### 4.5 同步读失败语义

| 读端点 | 读写交叠/视图不稳定 | 索引/分片/元数据不可读 | feed 缺口 |
| --- | --- | --- | --- |
| `/api/state/version` | 有限重读后仍不稳定 → 503 `retry` | 已有库缺 manifest/index、JSON/IO 损坏、revision/hash 不匹配 → 503（`manifest_missing`/`index_missing`/`manifest_invalid`/`index_hash_mismatch` 等）；仅真正空库返回 revision 0 | 不适用 |
| `/api/changes` | 200 `resync_required`（`read_unstable`） | 已变更分片不可读 → 200 `resync_required`（`Changed shard unreadable`）；元数据不可读 → 503 | 200 `resync_required`（`truncated`/`missing_revision`/`corrupt_batch`/`full`） |
| `/api/bootstrap` | 503 `retry` | 元数据/活跃分片不可读或缺失 → 503（含 `box_shard_missing`），不返回空盒 | 不适用 |
| `/api/boxes/<id>` | 503 `retry` | 502/503；不可见一律 404；活跃分片缺失不是空盒 | 不适用 |

原则：读接口宁可返回可重试错误或要求全量，也不返回"新清单 + 旧索引"的混合视图，更不把缺口伪装成空增量。

---

## 5. 写路径与契约

所有写接口都要求登录（Bearer Token）；管理接口额外要求 admin。所有多文件写入都遵守同一套事务规则（第 6 节）。

| 接口 | 用途 | 并发控制 | 幂等 |
| --- | --- | --- | --- |
| `POST /api/cells/commit` | 单格写入/编辑 | `expectedBoxRev` + `expectedContentHash` | `operationId` |
| `POST /api/cells/clear` | 单格出库 | 同上 | `operationId` |
| `POST /api/cells/batch` | 跨盒原子事务（移动/批量，最多 60 操作/20 盒） | `baseRevision` + 每个盒的 `boxRev/contentHash` | `operationId` |
| `POST /api/cells/save-box` | 整盒保存（服务端保留，当前客户端未调用；无客户端版本校验） | 无 | 无 |
| `POST /api/state/save` | 结构变更/公告/导入（旧契约） | 已有库整库保存必须同时带 `expectedManifestRevision` + `expectedIndexHash`；首次建库、公告/日志-only 例外 | 无 |
| `POST /api/attachments/commit` | 附件增删 | `expectedBoxRev` + `expectedContentHash` | — |
| `POST /api/admin/database/import` | 全库导入（admin） | 全库覆盖 | 无 |
| `POST /api/admin/users/<u>/transfer-private` | 私有资产转移（admin） | 全库写锁 | 无 |

**幂等只覆盖上表标注的四类接口**，重放表 `ops/commit_index.json` 只保留最近 **500** 条。
指纹包含盒/孔位/记录/期望版本（batch 还含 `baseRevision` 与各盒哈希）。缓存写入发生在库存提交之后、
响应之前：若进程在"manifest 已发布、缓存未写"之间崩溃，重试会**重新执行**并可能拿到 409 或产生第二次
结构写入，而不是重放——这是幂等表的真实边界。`save-box`/`state/save`/导入/转移没有 operationId，
客户端不能靠重试去重。

### 5.1 单格提交/出库

请求关键字段：`boxId`、`pos`、`expectedBoxRev`、`expectedContentHash`、`record`、`includeFullBox`、`operationId`。

- 版本不匹配 → `409 revision_mismatch`（带远端 boxRev/contentHash，客户端刷新后重试）。
- 盒对当前账号不可见（撤权、私有祖先、所有权转移）→ `404 Box not found`，不写入任何内容；
  旧客户端即使还拿着旧的 `boxRev/contentHash` 也不能提交已撤权盒的草稿。
- 同 `operationId` 同载荷 → 直接重放原响应，**不再写**；同 id 异载荷 → `409 operation_reused`。
- 成功返回：`boxMeta{boxRev,contentHash}`、`manifestRevision`、`indexRevision`、`indexHash`、`syncToken`、按需 `boxData`/`cellRecord`。
- 注意：客户端会带 `baseRevision`，但服务端的冲突判定以 `boxRev/contentHash` 为准，`baseRevision` 只用于日志与响应，不参与拒绝。
- 崩溃边界：重放缓存写在库存提交之后；若在两者之间被杀，重试会重新执行并可能 409，而不是重放（见第 5 节开头）。

### 5.2 跨盒事务 `/api/cells/batch`

一次请求包含多个操作，**同一个 revision** 内全部成功或全部不生效：

```json
{
  "baseRevision": 12,
  "operationId": "op-...",
  "expect": { "boxA": {"boxRev": 3, "contentHash": "…"}, "boxB": {"boxRev": 1, "contentHash": "…"} },
  "ops": [
    {"boxId": "boxA", "pos": "1-1", "clear": true},
    {"boxId": "boxB", "pos": "2-2", "record": {...}, "requireEmpty": true}
  ]
}
```

- `requireEmpty`：目标格被占用 → `409 position_occupied`，两边都不改（移动用）。
- 任一盒版本不匹配 → `409 revision_mismatch`，整批不写。
- 任一盒对调用者不可见 → `404 box_not_found`，整批不写（与读端点的隐藏语义一致）。
- 成功返回每盒的新 `boxRev/contentHash`、`manifestRevision`、`syncToken`。

### 5.3 整库保存 `/api/state/save`

结构变更（新建/删除/移动盒与文件夹、公告）仍走这里，保留旧契约。服务端做了五件事：

1. **成对前置条件**：已有库中会替换非空 `folders/boxes` 的整库保存，必须同时提供
   `expectedManifestRevision` 与 `expectedIndexHash`。缺一项、缺两项、revision 或 hash 任一不匹配
   → `409 revision_mismatch`（含 `missingPreconditions`/`remote`），不写入任何内容。真正的首次空库初始化
   不需要；公告-only 与日志-only 保存沿用原入口，不需要整库覆盖前置条件。元数据本身读不出时保存直接
   `503`，不会用空索引继续。
2. 先算哈希，只对**真正要改**的盒读旧分片、写 journal；`meta_map` 由本次请求的盒集合重建，
   因此普通账号看不到的旧盒会按可见范围保留，admin 的全量覆盖则删除未提交的旧盒。
3. 盒的 `contentHash`、可见性、所有者、文件夹都没变时**跳过整盒读取**（回显快照的常见情况）。
4. 丢弃与盒名相同的 `nameEn/nameZh`、空的派生字段后再算哈希，避免"回显即修改"。
5. 公告：`announcements` 数组由 admin 写入、普通账号保留旧值。**公告-only 保存**（无盒/目录/日志）
   直接 `revision + 1`、写索引/清单、追加一个**完整空批次**，不触碰库存；公告随 `changes` 与
   `bootstrap` 下发，客户端不需要为此全量。

**隐私撤回 → 保守 `full`**：若本次保存让既有目录的 `visibility/owner/parentId` 或既有盒的
`visibility/owner/folderId` 发生变化（可能让别的账号失去之前可见的内容），该 revision 的变更批次追加
`{"kind":"full"}`，旧客户端必须全量回退。纯改名、单格编辑不追加 `full`。

实测（34/100/500 盒，主机临时目录）：无变化保存 **6 次读、4 次写**（journal + index + manifest + feed），
p50 分别为 41.6 / 71.2 / 193.5 ms。`state/save` 没有 `operationId` 幂等表。

### 5.4 附件

- 只有 `plasmid` 和 `antibody` 类型允许携带附件。附件提交使用盒级乐观锁。
- 提交时**先写 journal（含待建 blob 与待删路径）→ 再上传 → 再写分片**；回滚删除本次新建的 blob，提交后补删 `removePaths` 的旧文件。
- 失败返回 `upload_new_failed` 并附 `repairTask`。
- `GET /api/attachments/open` 受权限校验，只能取自己可见盒的附件（未登录/无权限一律 404，不暴露文件是否存在）。

### 5.5 导入与转移（admin）

- 导入 = 全库覆盖：先验证认证/数据/可选附件清单 → journal（记录本次新建的 `blobs[].created`）→
  写新附件并读回校验 → 写分片/索引/清单/日志 → 删孤儿 → 清 journal；成功后追加 `{"kind":"full"}`。
  **业务数据先提交，认证库后导入**，认证失败返回 500 但业务数据保留。
- 新版备份可带可选顶层 `attachmentBlobs`，每项为 `{path, contentBase64, sha256, size}`。导入在任何写入前
  校验：类型、路径规格与 `attachments/{boxToken}/{pos}/` 绑定、是否覆盖全部引用、是否有重复/额外/未引用路径、
  base64 可解码、`size` 与解码长度一致、`sha256` 一致、空字节合法。目标同路径已存在且字节一致则复用；
  字节不同直接 `400` 拒绝，不覆盖。失败按 journal 的 `created` 清理本次新建 blob；原有附件不动。
- 旧备份没有 `attachmentBlobs`：仍按原合同恢复元数据，响应带
  `attachments.included=false` 与 `warnings:[{"code":"attachments_not_included"}]`，不声称附件字节已验证。
- 按源码，导入**保留现有 `datasetId`**（只有 manifest 缺字段时才生成一次）。因此导入不能被客户端
  当成"dataset 更换"信号，整库替换只能靠 `full`/`resync_required` 识别。
- 私有资产转移 = 把某账号的私有文件夹/盒转公开或转给他人：全局写锁 + journal + 索引 meta 与分片一起更新，
  成功后追加 `{"kind":"full"}`。被转移盒的分片会把逐格时间戳写成空（见第 9 节）。
- 两者都没有 `operationId` 幂等表；响应丢失后重试只能靠上层确认，不能靠服务端去重。

### 5.6 备份导出与还原完整性

- 定时备份（`build_database_backup_payload`）与管理员 JSON 导出（Docker 的 `MountedFsStorage`）共用同一个
  采集函数：在全局写锁的同一视图内读 manifest/index、全部分片、日志、认证配置和附件字节。分片
  `boxRev/contentHash` 与索引不一致、元数据缺失/损坏、被引用附件读不到，备份直接失败，不发布部分成功，
  也不删除/覆盖上一份有效备份。
- 备份仍为 `freezer-database-backup-v1`；`attachmentBlobs` 可选，旧读取方忽略即可：

  ```json
  "attachmentBlobs": [
    {"path": "attachments/<boxToken>/<pos>/<file>", "contentBase64": "...",
     "sha256": "<64 hex>", "size": 1234}
  ]
  ```

  没有附件时为 `[]`；旧备份完全没有该键。
- 管理员导入的 JSON body 上限为 **256 MiB**（仅此已鉴权入口）；其他接口仍为 20 MiB。更大的备份目前没有
  分块导入协议，必须另行设计。
- 库存源只有 `MountedFsStorage`（Docker/NAS 挂载或 Windows 本机目录）；备份采集只覆盖该源，已退役的
  远程 WebDAV 路径不再参与导出，也不得把历史远程路径描述成已验证附件字节。
- 备份持锁读取附件会延长写延迟；这是用一致性换取的已知代价（见第 9 节）。

---

## 6. 事务、崩溃恢复与错误语义

### 6.1 一次多文件写入的顺序

```
① 读旧状态（manifest/index/涉及分片）
② 构建新负载（纯内存）
③ 写 journal（logs/write_journal/<id>.json）
④ 写分片
⑤ 写索引（boxes_index.json）
⑥ 写清单（manifest.json）  ← 提交点
⑦ 发布变更流（一个完整批次）/ 审计日志
⑧ 删除 journal
```

⑦/⑧ 的相对顺序在不同入口略有差异（`state/save` 先发布 feed 再删 journal，`commit`/`batch`/`save-box`
先删 journal 再发布）。**feed 是派生数据**：发布失败只记日志并留下可检测缺口，绝不回滚已提交库存；
只有 journal 仍在时，重启才会按 target revision 补发。

journal v2 记录：`kind`、`baseRevision`、`targetRevision`、每个盒的 `prevRev/prevHash/prevPayload` 与 `nextRev/nextHash`、待删盒旧分片、旧 `indexPayload`/`manifestPayload`、`blobs`（`created` / `deleteOnCommit`）。需要前滚的入口（`commit`/`batch`/`save-box`/`import`/`transfer`/附件提交）额外记录**完整目标索引身份** `targetIndexHash`/`targetIndexRevision`；`state/save` 不提供该证明，恢复时只回滚。老 journal 没有目标索引身份时永不前滚。

### 6.2 启动恢复规则（HTTP 监听前）

| 磁盘状态 | 恢复动作 |
| --- | --- |
| `manifest.revision > target` | 已被更晚提交取代：只清 journal，不重放、不校验/覆盖更新版本 |
| `manifest.revision == target` | 判定已提交：manifest 指向的 index revision/hash 与每个 staged 分片都一致才清 journal；不一致 → 写阻塞并保留 journal |
| `manifest.revision == target-1` 且每个分片等于计划新值，**并且** journal 带完整 `targetIndexHash`/`targetIndexRevision`、磁盘索引 revision/hash 完全匹配、staged 盒 meta 与索引一致 | 前滚：用该已证明索引补写清单，清 journal |
| 上述前滚证据缺失（老 journal、索引未写/内容不匹配、分片不全、读失败） | 用 journal 的旧负载**整体回滚**，逐项校验；失败 → 保留 journal + 写阻塞 |
| journal 文件存在但不可读/结构不完整 | 不当作“无需恢复”：保留现场、写 `journal_invalid` 阻塞、恢复结果带 `invalidJournals` |
| 明确传入的 journal 路径不存在且无 invalid 记录 | 回滚证据缺失 → 失败并写 `rollback_evidence_missing` 阻塞，不返回成功 |
| 回滚/前滚完成 | 清 `write_blocked.json`（连同进程内兜底） |

- 真正空库（无 manifest/index/分片/journal）启动为 revision 0；已有库缺 manifest、缺 index、JSON/IO 损坏、
  manifest/index revision 或 hash 不匹配 → `503` 可诊断失败，不合成空索引/空快照。唯一例外是既有 Android
  契约允许的“manifest-only revision/indexRevision +1 而索引字节未变”兼容状态。
- **变更流补发**：提交已判定完成、但 feed 里缺 target revision 时，按 journal 可证明的事件补发一次
  （`import`/`private-transfer` 记 `full`；其他类型记精确的盒/删除事件）。同 revision 覆盖发布是幂等的。
- 补发只覆盖"journal 仍在"的窗口。journal 已删除而 feed 写失败时，缺口保持；`/api/changes` 对该区间
  返回 `resync_required`，不会返回空增量。
- 附件：回滚时删除 `blobs[].created`（即使写返回失败、文件实际已创建也按该清单尝试删除），提交时补做
  `blobs[].deleteOnCommit` 的删除；已存在的同路径附件不属于 `created`，不会被删。
- 启动时清理 `locks/box_*.lock`（硬杀会留锁，否则下一次写入要等 300 秒）。
- 启动时若确实恢复过 journal，会顺带扫一次孤儿附件。

### 6.3 写阻塞

`logs/write_blocked.json` 存在时：所有写接口返回 `503 inventory_not_ready`，读接口正常。管理员可 `POST /api/admin/recovery` 重跑恢复。写阻塞检查在取得全局写锁之后再次执行，因此已经在排队的写请求也不能越过刚设置的阻塞。若 marker 持久化失败，进程内仍保留同一阻塞（并记录错误），后续写在本进程内继续被拒绝；重启后只能依赖可写回磁盘的 marker，需管理员确认。损坏 journal、回滚证据缺失、提交版本与索引/分片不一致都会进入此阻塞。

### 6.4 错误码

| 状态 | 场景 |
| --- | --- |
| `403` | 缺少 rename/move/create 等权限（消息说明需要管理员授权） |
| `404 box_not_found` | 写入或读取对当前账号不可见的盒（撤权后草稿不可提交） |
| `409 revision_mismatch` | `boxRev`/`contentHash`/`baseRevision` 过期 |
| `409 operation_reused` | 同 `operationId` 不同载荷 |
| `409 position_occupied` | 移动目标已被占用 |
| `409 unreadable_shard` | 保存时旧分片读不出（拒绝覆盖不可读数据） |
| `409 revision_mismatch`（整库） | 已有库整库保存缺 `expectedManifestRevision`/`expectedIndexHash`、任一为空或与当前不匹配；库存不变 |
| `400 invalid_attachments` | 导入附件清单路径/绑定/覆盖/重复/base64/长度/哈希/同路径不同字节不合法；写入前拒绝 |
| `502` | 备份/导出采集失败（元数据、分片或引用附件不可读），不发布部分备份 |
| `503 retry` | 同步读跨越写入、两次都不稳定（version/bootstrap/box） |
| `503 manifest_missing` / `index_missing` / `manifest_invalid` / `index_invalid` / `metadata_unreadable` | 已有库元数据缺失或损坏，不返回成功空快照 |
| `503 box_shard_missing` | 活跃索引引用的分片不存在，bootstrap/单盒失败而不是空盒 |
| `503 inventory_not_ready` | 写阻塞（恢复未完成） |
| `503 journal_unavailable` | journal 写不出来（拒绝开始写入） |
| `503 storage_unavailable` | 底层 I/O 失败 |

### 6.5 崩溃窗口实测

| 窗口 | 结果 |
| --- | --- |
| 未写分片即被杀 | 重启回到旧快照，revision 不变 |
| 批量只写了一个分片 | 整体回滚，所有盒都回到旧值 |
| 写完索引、清单未写，journal 带完整 targetIndexHash 且磁盘索引匹配 | 前滚：revision +1，两盒都完整 |
| 索引已写但 journal 无目标索引证据 / 同 revision 索引目录被改 | 回滚完整旧视图，禁止发布混合目录/分片 |
| 私有转移只写完分片、索引未写 | 回滚旧归属，不把新分片与旧索引混成新版本 |
| 导入已写新 blob、分片未写 | 回滚按 journal.created 删除新 blob，已有同路径附件保留 |
| 清单已发布、响应丢失 | 判定已提交，只清理；重试得到重放或 409 |
| 清单已发布、feed 未写、journal 尚在 | 重启按 journal 补发完整批次；补发失败则区间 `resync_required` |
| 清单已发布、feed 未写、journal 已删 | 缺口保持，区间 `resync_required`，不会返回空增量 |
| 分片已写、清单未写时并发读 | 读端 503 `retry` 或 `resync_required`，不返回混合视图 |
| 附件已上传、分片未写 | 回滚删除新 blob |
| 提交后删除旧附件前被杀 | 恢复补删 |

---

## 7. 客户端行为

### 7.1 网页（`freezer-web.html`，`freezer-mobile.html` 兼容跳转）

- `checkServerRemoteChanges` 每 15 秒探测一次，隐藏页的定时轮询暂停。probe、delta 和 bootstrap 应用前校验会话和写入代数。
- 看到不同的数据集、授权范围或无法证明覆盖的增量时走 `bootstrap`。同范围内容变化优先拉 `/api/changes`，合并目录、盒、删除项、孔位时间戳和公告。
- 单格保存、出库与跨盒移动的写回执更新局部盒和观测版本。已应用版本和令牌由完整响应推进。提交整库结构变更时使用该负载所基于的已应用版本。
- 普通远端更新会保护未同步编辑。已确认授权变更时关闭旧盒、屏蔽旧工作台并清退该账号 PWA 快照。新授权视图到达后，仍授权的独立草稿继续可用。原先未确认的整库更改只把仍授权部分留作导出或复制，避免自动写回。
- 两处快照触发入口使用同一账号队列。已验证的范围变化发生后，即使第一次全量失败，也继续屏蔽旧工作台。清理失败会阻止当前会话从已标废的快照恢复。

### 7.2 移动端（`/mobile/`，含 APK）

- 首页按已应用游标请求增量。单盒读取、单格提交和跨盒移动可以更新局部状态，但不会推进已应用游标。两次响应交错时检查会话、写入代数和导航状态。
- 可见页面约每 15 秒核验范围，盒页和编辑弹层也参与，联网或回到前台时复核。授权变更时隐藏旧授权内容，清退旧快照，用可信全量替换状态。当前盒已失权或已成遮罩占位时退回首页。
- 授权快照保留 `scopeToken`。串行处理核验前的旧快照写入和当前账号清退。仍授权对照盒和草稿保留。离线时只能使用最后一次取得的授权视图，恢复联网后重新核验。
- 单格写入走 `saveCell`，跨盒移动走一次 `batch`，批量入库按既有路径串行提交。离线审计日志每 60 秒重试补传，带重试上限。
- **APK 差异**：资源来自 `http://localhost`，API 跨域；服务端 `do_OPTIONS`/`_write_json` 统一返回 CORS 头（回显 Origin，无 Cookie）。

### 7.3 冲突处理

- 写冲突一律**不静默覆盖**：返回 409，客户端提示"数据已被他人修改"，刷新后由用户决定。
- 移动遇到目标占用 → 提示"目标孔位已被占用，未做任何修改"。
- 写阻塞（恢复中）→ 提示"服务器正在恢复数据，请稍后重试"。

---

## 8. 安全与权限

- 认证：`users.json`（sha256 口令）+ Bearer Token，默认 TTL 168 小时；可在 `server_config.json` 配置。
- 权限：`userCanCreateBox/userCanDeleteBox/userCanRenameBox/userCanMoveBox/userCanRenameFolder/...`；
  权限是**服务端全局配置**（不是每账号一份），每个账号的有效权限由 role + 全局配置解析，admin 全通过。
  后端强制：缺权限时 `403`，前端隐藏不算数。
- 可见性：私有文件夹/盒只有所有者与 admin 可见，且隐私沿祖先链粘性继承；`/api/boxes`、`/api/changes`、
  `/api/bootstrap`、`/api/search` 与读/写单盒接口都做投影。
  - 不可见盒的详情/写入一律 `404`，不暴露存在性；
  - `bootstrap` 不返回占位盒的孔位与时间戳，旧分片的全局 `boxId::pos` 时间戳也按同一投影过滤；
  - `scopeToken` 把数据集/账号/role/有效权限/可见目录与盒身份绑在一起，权限变化即使没有库存 revision 也能被识别；
    索引未迁移时不声称支持（`accountScope=false`）。
- 私有资产转移只能由 admin 发起，会同步更新索引 meta 与分片并追加 `full`；转移后原所有者立即 404，
  新所有者获得读写能力。
- 公告只有 admin 能写入；普通账号保存时服务端保留现有公告，不会因整库保存被清空。
- 附件下载按盒的可见性校验，路径不允许逃逸数据目录。
- 管理员数据库导出/导入要求 admin；导出与定时备份共用锁定采集，导入的附件清单在业务写前校验路径绑定、
  覆盖、重复、base64/长度/SHA-256，并拒绝覆盖不同字节的已有附件。导入 body 上限仅对该已鉴权接口为
  256 MiB，其他接口不放大。

---

## 9. 已知边界与限制

1. **单实例**：同一数据目录只支持一个服务进程；启动时的锁清理基于这个前提。
2. **认证库不在 journal 范围**：导入/转移先提交业务数据，认证库单独写；认证导入失败返回 500 但业务数据保留（有回归用例）。
3. **附件孤儿**：`removePaths` 已做到"提交后删除、恢复补删"；删除失败只留日志，可被管理员扫描接口清理，但没有常驻 GC。
4. **回显整库保存**：带自定义译文/标签的盒仍会按真实变更重写（正确行为）；普通回显已幂等。
5. **验证环境**：真实 NAS、Windows 独立版运行时、iOS Safari/WKWebView、Android 真机未验证。
   Windows 独立版自带本机内置服务。本轮证据来自本机临时 Docker 源码服务与 Chromium 合成场景。
6. **变更流预算**：全局 5000 个计费点（每批次计 `max(1, 事件数)`），单版本上限 2000 事件、超出整版降级为
   `full`。落后超过预算的客户端会收到 `resync_required` 并走全量。
7. **未迁移索引**：索引 `boxMeta` 没有摘要时无法可靠投影，普通账号拿不到 `scopeToken`、`accountScope=false`；
   旧客户端继续用 `syncToken`/`revision`/`indexHash` 路径，不反复全量重试。
8. **纯权限变化没有库存 revision**：目录/盒隐私变化会追加 `full`，但只改 role/permissions 时既不推进
   revision 也不产生 full；只认 revision 的旧客户端无法发现，必须依赖 `scopeToken`（或下一次全量）。
   这是旧客户端长期离线的能力边界。
9. **私有资产转移清空逐格时间戳**：转移路径重写分片时把 `vialUpdatedAt` 写成 `{}`，被转移盒会失去
   逐格"最近更新"提示。本轮未改，列为待处理；数据内容本身不丢失。
10. **幂等边界**：`commit`、`clear`、`batch` 的可选 `operationId` 缓存仅 500 条且写在提交之后。
    清单发布后、重放结果落盘前中断时，重试可能得到版本冲突。
11. **写入版本**：单格以目标盒的期望版本和哈希做业务冲突判定。跨盒批量还要求请求的 `baseRevision` 等于服务端当前全局版本。
12. **公告-only revision 是空批次**：它推进 revision 并在 `changes`/`bootstrap` 带公告，但不会伪造盒事件；
    只按"boxes 非空"判断是否有变化的旧客户端会漏掉公告，需要看 `announcements` 或令牌。
13. **备份持锁读附件会延迟写入**：导出在全局写锁内读取全部分片和附件字节；附件越多/越大，普通写被阻塞
    的时间越长。这是保证同一视图的代价，不是可用性承诺。
14. **导入 body 256 MiB**：仅管理员数据库导入入口；超过仍会被拒绝。没有分块/流式恢复协议，超大备份需后续设计。
15. **附件清单使备份 JSON 变大**：字节以 base64 内嵌，约 4/3 增长；旧备份无该字段仍可恢复元数据但无法
    验证/补齐附件字节（响应会给出警告）。
16. **已退役的远程导出路径**：统一附件采集只覆盖 `MountedFsStorage`；旧的远程 WebDAV 导出路径已移除，
    不再有第二个远程存储源。历史备份可能没有 `attachmentBlobs`，恢复时不要把它描述为附件已完整备份。

---

## 10. API 速查

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/health` | 存活与存储就绪 |
| GET | `/api/state/version` | 轻探针（版本 + `syncToken`/`scopeToken` + `capabilities`） |
| GET | `/api/bootstrap` | 全量快照（含公告、按账号过滤的时间戳） |
| GET | `/api/changes?since=` | 完整批次增量；缺口/越界/`full` → `resync_required` |
| GET | `/api/boxes` / `/api/boxes/<id>` | 列表摘要 / 单盒详情（不可见 404，读写交叠 503 retry） |
| GET | `/api/folders` / `/api/search` | 目录 / 搜索（可见性投影） |
| POST | `/api/cells/commit` / `clear` | 单格写 / 清（`operationId` 幂等；撤权盒 404） |
| POST | `/api/cells/batch` | 跨盒原子事务（最多 60 操作/20 盒；`operationId`） |
| POST | `/api/cells/save-box` | 整盒保存（服务端保留；无幂等表） |
| POST | `/api/state/save` | 结构变更 / 公告 / 导入（旧契约；隐私撤回追加 `full`） |
| POST | `/api/attachments/commit` | 附件提交（盒级乐观锁） |
| GET | `/api/attachments/open` | 附件下载（鉴权；不可见 404） |
| POST | `/api/admin/database/import` | 全库导入（admin；附件清单校验/复用/拒绝覆盖；保留 `datasetId`，追加 `full`；body ≤256 MiB） |
| GET | `/api/admin/database/export` | 管理员 JSON 导出（admin；本机存储与定时备份共用锁定采集，含可选 `attachmentBlobs`） |
| POST | `/api/admin/database-backups/run` / `.../list` / `.../delete` | 定时/手动备份 bundle（含 data.json + manifest + excel） |
| GET | `/api/admin/database-backups/download?name=&file=` | 下载 bundle 快照或 excel 产物（admin；路径穿越拒绝） |
| POST | `/api/admin/users/<u>/transfer-private` | 私有资产转移（admin；追加 `full`） |
| POST | `/api/admin/attachments/sweep` | 孤儿附件扫描（只删未引用且超龄） |
| POST | `/api/admin/recovery` | 重跑写入恢复 |
| GET | `/api/metrics` | 延迟与存储读写计数（admin） |

---

## 11. 验证与证据

- `tests/p5/`（本轮实跑）：崩溃窗口 6/6、并发/冲突 7/7、冲突与写阻塞、单盒保存崩溃、遗留锁恢复、
  导入（含认证边界）、私有转移、附件回滚/删除/扫描、`test_feed_coverage` 0 失败、`test_read_consistency`
  0 失败、`test_scope_revocation` 10/10（含阶段 D 的旧分片时间戳与公告-only 增量）。
- 阶段 A/B 新增：`test_recovery_failures.py` 8/8（第二盒/清单失败+回滚失败、写阻塞、转移前滚/回滚、
  损坏 journal、缺 journal 证据、阻塞 marker 持久化失败）；`test_metadata_guard.py` 8/8（真正空库、
  缺 manifest/index、损坏元数据、revision/hash 错配、活跃分片缺失、成对保存前置条件、公告-only）。
- 阶段 C 新增：`test_backup_restore_integrity.py` 12/12（统一采集、附件字节/SHA-256/绑定、跨盒写期间
  备份阻塞、异根还原、冲突拒绝、复用、崩溃/写失败后 blob 清理）；Docker 内 `test_backup_bundle.py`
  46 passed、`test_backup_http.py` 16 passed。Android 服务端契约 20/20（`FREEZER_APP_DIR=deploy-package/docker`）。
- `tests/p5/desktop_move_e2e.mjs`、`mobile_move_e2e.mjs`、`cursor_e2e.mjs` 在实施会话曾因
  `spawn EPERM` 未运行，随后由另一 Harness 会话实际执行，最终退出码均为 0。三者数据夹具的首次 `state/save` 都在真正空库上，
  不需要成对前置条件；`cursor_e2e.mjs` 后续结构保存已带 `expectedManifestRevision`/`expectedIndexHash`，
  desktop/mobile 没有后续整库保存。未为运行测试而放宽断言或补写前置条件。
- 仓库测试（此前实跑）：`tests/test_private_read_isolation.py` 5/5、`tests/test_private_attachment_access.py` 8/8；
  `python -m py_compile deploy-package/docker/freezer_app.py` 通过。
- 最终严格游标用例在旧增量释放后 applied 保持 13，下一轮合并为 15，远端孔位、本地源与目标均与服务端一致。
  本次恢复和备份修复的验收范围见 [实施计划](STORAGE_RECOVERY_AND_BACKUP_EXECUTION_PLAN.md)。
  此前授权范围回归见 [同步正确性验收](SYNC_CORRECTNESS_EXECUTION_HANDOFF.md)。
- `docs/acceptance/2026-11-28/` 包含此前的视口和 APK 截图，为历史验收材料。

性能基线（本机临时目录、`MountedFsStorage`，非 NAS/Windows 运行时；p50 / 每 run 读 / 每 run 写）：

| 场景 | 34 盒 | 100 盒 | 500 盒 |
| --- | --- | --- | --- |
| `GET /api/state/version`（无变化） | 6.0 ms / 2 / 0 | 9.3 ms / 2 / 0 | 40.7 ms / 2 / 0 |
| `GET /api/bootstrap`（3 次） | 60.6 ms / 36 / 0 | 320.9 ms / 102 / 0 | 382.2 ms / 502 / 0 |
| `POST /api/state/save`（无变化） | 41.6 ms / 6 / 4 | 71.2 ms / 6 / 4 | 193.5 ms / 6 / 4 |
| `GET /api/changes`（bench 自带：since==revision 的**空增量**） | 13.2 ms / 5 / 0 | 24.7 ms / 5 / 0 | 99.1 ms / 5 / 0 |

单格提交 **10 读/6 写**，两盒批量 **10 读/7 写**（与基线一致）。

**真实 34 盒增量单独记录**（bench 自带 changes 行不是"有变化"的增量）：先提交 1 格，再
`GET /api/changes?since=<提交前 revision>`，8 次全部 `ok` 且只含该盒 —— **p50 7.7 ms，4 读/run，0 写/run**。
两类数据不要混用：空增量 5 读是覆盖检查 + 索引/清单；有变化增量 4 读是 manifest + index + 该盒分片。
