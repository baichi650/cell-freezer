# Freezer Android 合同测试（`ANDROID_CONTRACT_TEST.md`）

本文件逐条验证 `deploy-package/` 服务端提供的接口契约，以及 `android-app/` 客户端
如何消费这些契约。所有响应样例都是**真实服务端返回值**，由
`android-app/tests/contract/capture_samples.py` 在 2026-11-22 抓取（见
`android-app/tests/contract/samples.txt`）。

服务端基线：`deploy-package/freezer_app.py`，以及 Docker Compose 实际构建的
`deploy-package/docker/freezer_app.py`。**两份都跑同一套测试，全部通过。**
未适配 `V2.1/`、`V2.2/`、旧 WebView 壳或小程序端。

---

## 1. 如何运行

```powershell
$env:PYTHONIOENCODING='utf-8'

# 默认后端：deploy-package/freezer_app.py
python .\android-app\tests\contract\test_server_contract.py

# Docker Compose 实际构建的那份
$env:FREEZER_APP_DIR = "deploy-package/docker"
python .\android-app\tests\contract\test_server_contract.py
Remove-Item Env:FREEZER_APP_DIR

# 重新抓取响应样例
python .\android-app\tests\contract\capture_samples.py
```

测试会为每个用例启动一个**真实后端**（`UiStaticService`，端口 0，独立
`dataRoot`），不读写仓库里的任何运行数据。

### 实际结果

| 后端 | 结果 | 耗时 |
| --- | --- | --- |
| `deploy-package/freezer_app.py` | **20/20 passed** | 12.9 s |
| `deploy-package/docker/freezer_app.py` | **20/20 passed** | 12.9 s |
| `pytest` 收集同一文件 | **20 passed** | 12.9 s |

本机既有的服务端回归套件同样通过（`android-app/tests/run_server_regressions.py`）：

```
tests/test_private_read_isolation.py         5/5 passed
tests/probe_visibility_read_endpoints.py     RESULT: no leak detected on any read endpoint
```

> `run_server_regressions.py` 只做一件事：把 `tempfile.mkdtemp` 换成普通 `mkdir` 后再加载
> 原套件。原因是本机沙箱会给 0700 目录一个不可继承的 DACL，导致套件内部下一次
> `mkdir` 报 `PermissionError`——与服务器行为无关。**测试文件本身未被修改。**

---

## 2. 认证契约

### 2.1 `GET /api/health`（无需认证）

APK 的「测试连接」按钮只打这个接口。

```json
{
  "ok": true,
  "service": "freezer-local",
  "webdavReady": true,
  "storageBackend": "mounted_fs",
  "dataRoot": "...",
  "miniAuth": { "configured": true, "userCount": 3, "tokenTtlHours": 168, "adminCount": 1 }
}
```

| 客户端断言 | 代码位置 |
| --- | --- |
| 不需要 token | `FreezerApi.health(origin)`，`authenticated = false` |
| 读 `webdavReady` + `storageBackend` + `miniAuth` 显示连接结果 | `AuthRepository.testConnection` |
| 测试：`test_health_requires_no_auth` | ✅ 通过 |

### 2.2 `POST /api/auth/login`

**200** —— 顶层 `token`、`session`、`webdavReady`、`auth`：

```json
{
  "ok": true,
  "token": "uWjews-dchEvxTJS6bM_e8hXcfusuHm7CaEZ4LpWpdg",
  "session": {
    "token": "uJews…",
    "username": "alice",
    "displayName": "Alice",
    "role": "user",
    "createdAt": "2026-11-22T09:04:26Z",
    "expiresAt": "2026-11-29T09:04:26Z",
    "permissions": { "userCanCreateBox": true, "...": "…" }
  },
  "browserSessionRemembered": false,
  "passwordRemembered": false,
  "webdavReady": true,
  "auth": { "configured": true, "userCount": 3, "tokenTtlHours": 168, "adminCount": 1 }
}
```

**401** —— 凭据错误：

```json
{ "ok": false, "reason": "invalid_credentials", "message": "Invalid username or password" }
```

| 客户端断言 | 代码位置 |
| --- | --- |
| 只读顶层 `token`，不强依赖 `session.token` | `LoginResponse.token` |
| 令牌经 Keystore AES-GCM 加密后存 DataStore | `SettingsStore.saveSession` + `SecureStore.encrypt` |
| 密码不落盘（只存在内存中的 UI state） | `LoginViewModel.LoginUiState.password` |
| `401` 清令牌回登录页，不自动重试 | `BaseViewModel.handleUnauthorized` |
| 测试：`test_login_logout_contract`、`test_login_rejects_bad_password` | ✅ 通过 |

### 2.3 `POST /api/auth/logout`

登出后旧 token 立即失效（再请求 `/api/bootstrap` 得到 401）。测试
`test_login_logout_contract` 验证了这一点。

---

## 3. 读取契约

### 3.1 `GET /api/bootstrap`

返回 `user` / `folders` / `boxesFull` / `vialUpdatedAt` / `manifestRevision` /
`indexRevision` / `indexHash` / `remoteUpdatedAt` / `announcements` / `preferences`。

`boxesFull` 的每个值都是**完整容器对象**，孔位在 `vials` 里：

```json
{
  "box_pub": {
    "id": "box_pub",
    "name": "公开盒",
    "nameZh": "公开盒",
    "nameEn": "Public Box",
    "folderId": "f_pub",
    "rows": 3,
    "cols": 3,
    "rowLabels": null,
    "colLabels": null,
    "vials": {
      "1-1": { "type": "cell", "name": "HepG2_CONTRACT", "p": "P3",
               "date": "2026-03-01", "remark": "contract seed" }
    },
    "visibility": "public",
    "ownerUsername": "",
    "sortOrder": 1
  }
}
```

**私有隔离（必须照做）** —— 别人看不到的节点被替换为占位：

```json
{
  "folders": [
    {
      "id": "f_priv", "parentId": null, "sortOrder": 2,
      "name": "私人文件夹", "nameZh": "私人文件夹", "nameEn": "Private Folder",
      "totalBoxes": 0, "totalCapacity": 0, "totalSamples": 0,
      "visibility": "private", "ownerUsername": "",
      "_noAccess": true, "_placeholder": true
    }
  ],
  "boxesFull": {
    "box_priv": {
      "id": "box_priv", "name": "私人容器", "folderId": "f_priv",
      "rows": 0, "cols": 0, "vials": {},
      "visibility": "private", "ownerUsername": "",
      "_noAccess": true, "_placeholder": true
    }
  }
}
```

| 客户端断言 | 代码位置 |
| --- | --- |
| `authored.boxesFull` 落 Room，`vials` 存**原始 JSON 文本**（未知字段不丢） | `CatalogRepository.refreshBootstrap`（`vialsJson`） |
| 占位容器 `hasDetail=false`、`capacity=0`、不入网格 | `BoxPayload.isPlaceholder`、`BoxUiState.isPlaceholder` |
| 占位文件夹渲染为锁定行，点击不发请求 | `HomeScreen`（`PlaceholderRow`） |
| 客户端**不实现**祖先链可见性算法 | 无任何等价实现；只读服务端返回的 `_placeholder`/`404` |
| 测试：`test_bootstrap_shape_and_placeholders` | ✅ 通过 |

### 3.2 `GET /api/boxes/{id}`

**200** —— `box` + `folder` + `summary` + `boxMeta` + `boxVialUpdatedAt` + `manifest`：

```json
{
  "ok": true,
  "box": { "id": "box_pub", "rows": 3, "cols": 3, "vials": { "...": {} } },
  "folder": { "id": "f_pub", "name": "公开柜" },
  "summary": { "id": "box_pub", "sampleCount": 2, "capacity": 9, "boxRev": 2, "contentHash": "6e39e25d" },
  "boxMeta": { "boxRev": 2, "contentHash": "6e39e25d",
               "updatedAt": "2026-11-22T09:04:26Z", "file": "boxes/box_pub.json" },
  "boxVialUpdatedAt": { "2-2": "2026-11-22T09:04:26Z" },
  "manifest": { "revision": 2, "indexRevision": 2, "indexHash": "f883b6d6", "updatedAt": "…" }
}
```

**404（无权访问）** —— 与「容器不存在」**逐字节相同**（服务端不作存在性预言机）：

```json
{ "ok": false, "message": "Box not found" }
```

实测：`identical_to_missing: true`。

| 客户端断言 | 代码位置 |
| --- | --- |
| 404 → 刷新当前页并回列表，不猜权限 | `BoxViewModel.refresh`（`notFound = true`） |
| 只轮询**当前打开**的容器，15 s，前台 | `BoxViewModel.startPolling`（`POLL_INTERVAL_MS = 15_000`） |
| 轮询先比 `boxRev`/`contentHash`，未变不重组 | `BoxViewModel.startPolling` 中的 diff |
| 测试：`test_box_detail_404_is_indistinguishable_from_missing` | ✅ 通过 |

### 3.3 `GET /api/search?q=`

```json
{
  "ok": true,
  "items": [
    { "boxId": "box_pub", "boxName": "公开盒", "folderId": "f_pub",
      "folderName": "公开柜", "pos": "1-1", "name": "HepG2_CONTRACT",
      "type": "cell", "hasAttachments": false }
  ]
}
```

上限 200；空关键词返回空数组而非报错。

| 客户端断言 | 代码位置 |
| --- | --- |
| 有网走 `/api/search`，无网回退本地 Room | `SearchViewModel.runSearch` |
| 本地搜索用整串子串（与服务端同语义），`LIMIT 200` | `SampleDao.search` + `SearchViewModel.MAX_RESULTS` |
| 客户端只对 ≤200 条做二次排序 | `SearchViewModel.sortResults` |
| 测试：`test_search_returns_capped_items` | ✅ 通过 |

---

## 4. 写入契约

### 4.1 `POST /api/cells/commit` → `full_box`

请求（每个写请求都带乐观锁）：

```json
{
  "boxId": "box_pub", "pos": "2-2",
  "expectedBoxRev": 1, "expectedContentHash": "…",
  "includeFullBox": true,
  "record": { "type": "cell", "name": "HepG2", "p": "P3", "date": "2026-03-01" }
}
```

响应（`mode = "full_box"`：`boxData` 是**完整容器对象**，孔位在 `boxData.vials`）：

```json
{
  "ok": true, "boxId": "box_pub", "pos": "2-2",
  "manifestRevision": 2, "indexRevision": 2, "indexHash": "f883b6d6",
  "boxMeta": { "boxRev": 2, "contentHash": "6e39e25d",
               "updatedAt": "2026-11-22T09:04:26Z", "file": "boxes/box_pub.json" },
  "authoritative": {
    "mode": "full_box",
    "boxData": {
      "id": "box_pub", "name": "公开盒", "folderId": "f_pub", "rows": 3, "cols": 3,
      "visibility": "public", "ownerUsername": "", "sortOrder": 1,
      "vials": {
        "1-1": { "type": "cell", "name": "HepG2_CONTRACT", "p": "P3",
                 "date": "2026-03-01", "remark": "contract seed" },
        "2-2": { "type": "cell", "name": "HepG2", "p": "P3", "date": "2026-03-01",
                 "sequence": "", "endotoxinFree": "", "concentration": "",
                 "antibodyManufacturer": "", "antibodyCatalogNumber": "",
                 "antibodySpecies": "", "plasmidName": "", "strainName": "",
                 "remark": "", "attachments": [] }
      }
    },
    "boxVialUpdatedAt": { "2-2": "2026-11-22T09:04:26Z" }
  },
  "repairTask": null
}
```

> **关键点**：`authoritative.boxData` 是完整 `BoxPayload`，不是
> `Map<String, VialRecord>`。客户端 DTO 把它声明成 `BoxPayload?`，孔位在
> `boxData.vials: Map<String, JsonObject>`。这一点有专门的单元测试
> （`ApiModelsTest.full box authoritative carries boxData with nested vials`）和
> 契约测试（`test_commit_full_box_mode_carries_complete_payload`）双重守护。

### 4.2 `POST /api/cells/commit` → `summary_ref`

容器序列化后 > 320 KB 时（`FULL_BOX_RESPONSE_THRESHOLD_BYTES = 320 * 1024`），
响应**没有** `boxData`：

```json
{
  "ok": true, "boxId": "box_big", "pos": "4-4",
  "manifestRevision": 3, "boxMeta": { "boxRev": 2, "contentHash": "0d4f7bc5", "...": "…" },
  "authoritative": {
    "mode": "summary_ref",
    "refreshedBoxShardRef": { "file": "boxes/box_big.json", "boxRev": 2,
                              "contentHash": "0d4f7bc5", "updatedAt": "…" },
    "boxSummary": { "boxId": "box_big", "boxRev": 2, "contentHash": "0d4f7bc5", "updatedAt": "…" },
    "cellRecord": { "type": "cell", "name": "BIG_NEW", "remark": "XXXX…", "...": "…" }
  },
  "repairTask": null
}
```

| 客户端断言 | 代码位置 |
| --- | --- |
| `full_box` → 直接落 Room，省一次 GET | `WriteRepository.applySuccessfulWrite` → `CatalogRepository.storeFullBox` |
| `summary_ref` → 立即 `GET /api/boxes/{id}` | `WriteRepository.applySuccessfulWrite` → `catalog.refreshBox` |
| 测试：`test_commit_summary_ref_mode_has_no_box_data` | ✅ 通过（用真实 >320 KB 容器） |

### 4.3 `POST /api/cells/clear`

请求体同 commit；服务端强制 `record = {}`。成功后该孔位从 `vials` 消失。

日志动作约定：清空对应 `action = "take"`。

### 4.4 409 分类（manifest-only vs box revision）

**（a）目标容器版本变了**：

```json
{
  "ok": false,
  "reason": "revision_mismatch",
  "message": "Remote box revision/contentHash mismatch",
  "remote": { "boxRev": 2, "contentHash": "6e39e25d", "file": "boxes/box_pub.json" }
}
```

**（b）只有整库版本变了**：

```json
{ "ok": false, "reason": "revision_mismatch", "remote": { "manifestRevision": 520 } }
```

两种情况的区别就是 `remote` 里有没有 `boxRev`。客户端因此这样分派：

| 情况 | 客户端动作 | 代码位置 |
| --- | --- | --- |
| `409` 且 `remote.boxRev == null`（manifest-only） | 重新 GET 容器；`boxRev`/`contentHash` **未变**则自动重试一次；变了则转成冲突 | `WriteRepository.submitOnce` |
| `409` 且 `remote.boxRev != null` | 进入冲突界面，**保留输入**，可「刷新并保留输入」 | `WriteOutcome.Conflict` → `ConflictState` |
| 分类判据 | `ApiResult.Err.isManifestOnlyConflict` / `.isBoxConflict` | `core/Result.kt` |

测试：`test_conflict_manifest_only_vs_box_revision`（两种形态都断言 `remote` 的键）、
`ApiErrorClassificationTest`（8 个用例）。

### 4.5 500 与 502

| 状态 | 语义 | 客户端动作 | 代码位置 |
| --- | --- | --- | --- |
| `500` `upload_index_failed` / `upload_manifest_failed` | 并发踩踏，非用户问题 | 退避 **800 ms / 2 s**，各自先 GET 刷新 `boxRev`，最多重试 **2** 次；仍失败提示「服务器繁忙，请稍后重试（这不是数据冲突）」 | `WriteRepository.submitOnce` / `SERVER_RETRY_*_MS` |
| `502` `restore_incomplete` | 写入失败且回滚也失败 | **立即停止**，不重试，弹窗展示 `repairTask` | `WriteRepository.submitOnce`（提前 return）+ `RestoreState` |

502 响应形态（服务端 `_execute_simple_record_commit`）：

```json
{
  "ok": false,
  "reason": "restore_incomplete",
  "message": "Commit failed and rollback incomplete: …",
  "rollback": "restore_incomplete",
  "repairTask": { "id": "repair_…", "status": "open",
                  "residualPaths": ["manifest.json"], "repairPlan": { } }
}
```

客户端把「502 + reason=restore_incomplete」与「500」严格区分：
`ApiResult.Err.isRestoreIncomplete` 只在 `status == 502 && reason == "restore_incomplete"` 时为真。

> 说明：真实 502 需要构造「上传成功但回滚也失败」的双重故障，无法在不改服务端的前提下
> 稳定复现。因此该分支由**单元测试**覆盖判据与界面状态
> （`WriteFlowTest.502 restore incomplete is a stop signal with a repair task`），
> 服务端返回该形态的代码路径在 `deploy-package/freezer_app.py:8191-8197`（docker: `8678-8684`）。

### 4.6 `POST /api/logs`

日志接口是 `/api/logs`，**不是** `/api/logs/append`。

请求：

```json
{
  "cellChangeLogs": [
    {
      "at": "2026-11-22T05:30:00.000Z",
      "action": "take",
      "boxId": "box_pub",
      "boxName": "公开盒",
      "folderId": "f_pub",
      "folderPath": "公开柜",
      "pos": "1-1",
      "before": { "type": "cell", "name": "HepG2_CONTRACT" },
      "after": null
    }
  ]
}
```

响应：

```json
{ "ok": true, "cellChangeCount": 1, "backupCount": 0, "message": "",
  "files": { "cellChange": "logs/cell_change_tail.json", "sync": "logs/sync_tail.json" } }
```

| 客户端断言 | 代码位置 |
| --- | --- |
| 接口是 `POST /api/logs` | `FreezerApi.appendLogs` |
| `before`/`after` 空样本传 `null`（省略字段），不是 `{}` | `VialFields.forLog` |
| **不发送** `actor`，由服务端按会话补写 | `CellChangeLog` 无 `actor` 字段；测试断言序列化结果不含 `actor` |
| commit 成功**之后**才发日志 | `WriteRepository.saveCell` 顺序 |
| 日志失败 → `pending_logs`，**不回滚**样本 | `WriteRepository.queueLogs` |
| 批量：整批一次日志，共享 `batchId`/`batchSize` | `WriteRepository.batchPut` |
| 只记录真正变化的格子（`before != after`） | `WriteRepository.saveCell` |
| 测试：`test_logs_endpoint_appends_actor_server_side`、`test_logs_rejects_without_auth` | ✅ 通过 |

实测确认：写入的日志行在 `GET /api/logs` 里能查到，且 `actor.username == "alice"`
（客户端没传，是服务端补的）。

---

## 5. 数据完整性契约

### 5.1 写入是整条替换，不是字段合并

实测（`test_partial_submit_drops_fields_proving_the_rule`）：

1. 先写完整抗体记录 `{type, name, remark, host, manufacturer, catalogNumber}`。
2. 再只提交 `{type, name}`。
3. 结果 `remark`、`host` 等服务端**静默清空**。

**客户端对策**：编辑页从**原始 JSON 深拷贝**开始，提交时整条序列化回去
（`VialFields.merge`），绝不提交字段增量。

### 5.2 未知字段必须原样回传

`test_full_record_replace_keeps_unknown_and_antibody_fields` 验证：

- 写入带 `customFieldXYZ` 的记录 → 服务端保留；
- 只改名称、把读到的整条记录回传 → `customFieldXYZ` 与其余字段**全部仍在**。

客户端实现：`boxes.vialsJson` 存服务端原始 JSON 字符串，编辑时解析成 `JsonObject`，
`VialFields.merge` 以它为基底。

### 5.3 抗体双命名

| 场景 | 实测行为 |
| --- | --- |
| 提交网页端名字（`host`/`manufacturer`/`catalogNumber`） | 原样保留，并额外生成空的 `antibodyManufacturer` 等字段 |
| 提交服务端名字（`antibody*`） | 原样保留，**不会**回填 `host`/`manufacturer` |

**客户端对策**（`VialFields.host/manufacturer/catalogNumber`）：
读 `host ?? antibodySpecies`、`manufacturer ?? antibodyManufacturer`、
`catalogNumber ?? antibodyCatalogNumber`；写统一用网页端名字。

### 5.4 类型裁剪

服务端 `normalize_vial_record` 只做**三组**裁剪，没有别的：

```python
if record["type"] not in {"plasmid", "antibody"}:
    record["attachments"] = []
if record["type"] != "plasmid":
    record["endotoxinFree"] = ""
    record["concentration"] = ""
if record["type"] != "antibody":
    record["antibodyManufacturer"] = ""
    record["antibodyCatalogNumber"] = ""
    record["antibodySpecies"] = ""
```

实测 `test_vial_type_field_trimming`（对 `cell`）证实：`concentration` /
`endotoxinFree` / `antibody*` 被清空，而 **`sequence` / `plasmidName` /
`strainName` / `p` / `date` / `host` / `manufacturer` / `catalogNumber` 全部保留**。

客户端必须严格照这份表，不能"多裁"：

```kotlin
VialFields.notApplicable("cell")     // endotoxinFree, concentration, antibody*
VialFields.notApplicable("plasmid")  // 只剩 antibody*（附件由 keepsAttachments 处理）
VialFields.notApplicable("antibody") // 只剩 endotoxinFree, concentration
```

> **这条是返工修过的。** 早期版本对 `cell` 还删掉 `sequence` / `plasmidName` /
> `strainName`，等于客户端单方面丢掉了服务端本来会保存的数据。
> 现在 `notApplicable` 只返回服务端真正会清空的键，并有
> `VialFieldsTest.notApplicable lists exactly the server trimming contract`
> 与 `non-relevant fields the server preserves are not silently deleted` 两个
> 测试防止回退。

类型切换的确认框只列出**本次真的要删、且确实有值**的字段
（`SampleFormSpec.fieldsDropped(type, target, values, original)`），不会提到其实会保留的字段。
附件单独占一行：目标类型不是 plasmid/antibody 且原记录有附件时，会明确提示"附件"将被删除。

契约测试 `test_attachments_are_trimmed_outside_plasmid_and_antibody` 固化服务端侧：
antibody 与 plasmid 保留 `attachments`，cell 的 `attachments` 被清空。

### 5.4.1 "空 vs 非空"的求值顺序（同一个坑，三轮才修干净）

服务端判断一条记录算不算空，顺序是**固定**的：

```
normalize_vial_record:
  1. 折叠别名  manufacturer/company/companyName        -> antibodyManufacturer
              catalogNumber/catalogNo/catNo/sku        -> antibodyCatalogNumber
              species/antibodySource/source/...
                 /antibodyStorageTemp/storageTemp      -> antibodySpecies
  2. 按 type 清空：非 plasmid/antibody -> attachments = []
                   非 plasmid        -> endotoxinFree = "", concentration = ""
                   非 antibody       -> antibodyManufacturer/CatalogNumber/Species = ""
has_record_content:                 # 只在 1、2 都做完之后才判
  3. 看 name/p/date/sequence/endotoxinFree/concentration/antibody*/plasmidName/strainName/remark
     及 attachments
```

实测（`test_emptiness_is_type_dependent`，9 组对照）：

| 记录 | 服务端结果 |
| --- | --- |
| `{type:antibody, manufacturer:CST}` | **KEPT** |
| `{type:antibody, catalogNumber:1234}` | **KEPT** |
| `{type:cell, manufacturer:CST}` | EMPTY（先被清空） |
| `{type:plasmid, catalogNumber:1234}` | EMPTY |
| `{type:plasmid, concentration:500}` | **KEPT** |
| `{type:cell, concentration:500}` | EMPTY |
| `{type:antibody, endotoxinFree:yes}` | EMPTY |
| `{type:cell, plasmidName:pX}` | **KEPT** |

客户端 `VialFields.hasContent` 必须完全按这个顺序实现：先 `notApplicable(type)` 算出会被
清空的键，别名只在其**目标键未被清空**时才计入。少任一步，就会在 `store` / `clear`
这个二选一上和服务端分歧——后果是**数据被误删**或**日志记反**。

### 5.5 孔位键必须是 `行-列`

契约测试 `test_aggregate_position_key_format` 证明：服务端**不校验边界和格式**，
`A1` 也会被当成合法键存下去（产生网页端永远看不到的「幽灵孔位」）。

客户端唯一生成键的地方是 `PositionCodec.toKey(row, col)`；`A1` 只由
`PositionCodec.display()` 产出、只用于显示。8 个单元测试守护这一点。

---

## 6. 验收标准对照

| 交接文档验收项 | 状态 | 证据 |
| --- | --- | --- |
| `android-app/` 是独立可编译工程 | ✅ | `:app:assembleDebug` 成功 |
| `:app:assembleDebug` 成功 | ✅ | `app-debug.apk` 19,873,151 B |
| Kotlin 无重复 DTO、无不可编译示例 | ✅ | 单一 `ApiModels.kt`；`compileDebugKotlin` 通过 |
| 登录后可进入文件夹、容器、孔位详情 | ✅（逻辑层 + 编译） | `FolderScreen` / `BoxDetailScreen` / `SampleDetailSheet` |
| 断网可浏览最近缓存的 3 个容器并显示离线时间 | ✅（逻辑层） | `HomeViewModel.offline` + `StatusBanner`（`TimeText.relative`） |
| 409 manifest-only 与 box-revision 行为不同 | ✅ | `WriteRepository.submitOnce` + 2 个测试 |
| 单格写入后网页端能看到样本和日志 | ✅（服务端侧已验证） | `test_logs_endpoint_appends_actor_server_side` |
| 批量 8 格第 4 格冲突 → 报告已写入 3 格 | ✅（逻辑层） | `WriteRepository.batchPut` + `WriteFlowTest` |
| 完整抗体记录只改名称后其余字段仍存在 | ✅ | `test_full_record_replace_keeps_unknown_and_antibody_fields` |
| 未知字段 `customFieldXYZ` 往返后仍存在 | ✅ | 同上 + `VialFieldsTest` |
| 清空后日志 `action` 为 `take` | ✅ | `WriteRepository.TAKE_ACTION` + `WriteFlowTest` |
| `/api/health`、登录、bootstrap、box、search | ✅ | 契约测试 7 个用例 |
| cells commit、cells clear | ✅ | 契约测试 3 个用例 |
| `/api/logs` 成功与 502 pending_logs 流程 | ✅ 成功路径 / ✅ 502 为单元覆盖 | `test_logs_*` + `WriteFlowTest` |
| full_box、summary_ref | ✅ | 两个契约测试 + 两个单元测试 |
| manifest-only 409、box revision 409 | ✅ | `test_conflict_manifest_only_vs_box_revision` |
| 私有文件夹与私有容器占位行为 | ✅ | `test_bootstrap_shape_and_placeholders` + `test_private_read_isolation` |

### 未在本轮验证的项

| 项 | 原因 |
| --- | --- |
| 真机安装、冷启动 ≤1.5 s、81 孔渲染 ≤300 ms | 构建机无 Android 设备/模拟器（`adb devices` 为空，无 KVM） |
| 「网页端能看到手机端改动」端到端 | 需要网页端 + 手机同时在线；服务端侧日志与数据已分别验证 |
| 502 `restore_incomplete` 的真实服务端触发 | 需要构造双重故障，且不允许改服务端 |
| 玻璃主题真机帧率 | 同上，无设备 |

---

## 7. 抓样脚本

`android-app/tests/contract/samples.txt` 是 `capture_samples.py` 的完整输出，
包含本文引用的全部原始响应（含被截断的超长字段）。重新生成：

```powershell
python .\android-app\tests\contract\capture_samples.py | Out-File -Encoding utf8 `
  .\android-app\tests\contract\samples.txt
```
