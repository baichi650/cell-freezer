package com.freezer.mobile.data.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DTO decoding against the real server payload shapes.
 *
 * The critical one is `authoritative.boxData`: it is a complete [BoxPayload] whose
 * `vials` live inside it, so `boxData.vials` must decode as a map of raw records,
 * not as a `Map<String, VialRecord>` at the top level of `authoritative`.
 */
class ApiModelsTest {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }

    @Test
    fun `login response exposes token session and auth`() {
        val body = """
            {
              "ok": true,
              "token": "tok_123",
              "session": {
                "token": "tok_123",
                "username": "alice",
                "displayName": "Alice",
                "role": "user",
                "permissions": {"userCanCreateBox": true},
                "createdAt": "2026-11-22T00:00:00Z",
                "expiresAt": "2026-11-29T00:00:00Z"
              },
              "storageReady": true,
              "auth": {"configured": true, "userCount": 3, "tokenTtlHours": 168}
            }
        """.trimIndent()
        val decoded = json.decodeFromString(LoginResponse.serializer(), body)
        assertEquals("tok_123", decoded.token)
        assertEquals("alice", decoded.session?.username)
        assertEquals("user", decoded.session?.role)
        assertEquals(true, decoded.session?.permissions?.get("userCanCreateBox"))
        assertTrue(decoded.storageReady)
        assertEquals(168, decoded.auth?.tokenTtlHours)
    }

    /**
     * Readiness matrix for the two payload shapes the app can meet:
     * a current server (both fields), an older server (legacy alias only) and a
     * partial payload (neither). `storageReady` always wins, and absence is
     * never decoded as "ready".
     */
    @Test
    fun `readiness prefers storageReady and never defaults to ready`() {
        fun login(body: String) = json.decodeFromString(LoginResponse.serializer(), body)
        fun health(body: String) = json.decodeFromString(HealthResponse.serializer(), body)

        // Current server: storageReady wins in both directions.
        assertTrue(login("""{"ok":true,"token":"t","storageReady":true,"webdavReady":true}""").storageReady)
        assertTrue(login("""{"ok":true,"token":"t","storageReady":true,"webdavReady":false}""").storageReady)
        // The state that matters: reachable server, storage not ready, and a
        // stale legacy alias must not turn it back into "ready".
        assertTrue(!login("""{"ok":true,"token":"t","storageReady":false,"webdavReady":true}""").storageReady)
        assertTrue(!health("""{"ok":true,"storageReady":false,"webdavReady":true}""").storageReady)

        // Old server: the legacy alias is the only source, both values honoured.
        assertTrue(login("""{"ok":true,"token":"t","webdavReady":true}""").storageReady)
        assertTrue(!login("""{"ok":true,"token":"t","webdavReady":false}""").storageReady)
        assertTrue(health("""{"ok":true,"webdavReady":true}""").storageReady)

        // Neither field: not ready.
        assertTrue(!login("""{"ok":true,"token":"t"}""").storageReady)
        assertTrue(!health("""{"ok":true,"service":"freezer-local"}""").storageReady)

        // An explicit JSON null on the modern field falls back to the alias.
        assertTrue(login("""{"ok":true,"token":"t","storageReady":null,"webdavReady":true}""").storageReady)
    }

    @Test
    fun `bootstrap boxesFull holds complete box payloads`() {
        val body = """
            {
              "ok": true,
              "user": {"username":"alice","displayName":"Alice","role":"user","permissions":{}},
              "folders": [
                {"id":"f_pub","name":"公开柜","nameZh":"公开柜","nameEn":"Public","parentId":null,
                 "totalBoxes":1,"totalCapacity":81,"totalSamples":1,"visibility":"public",
                 "ownerUsername":"","sortOrder":1}
              ],
              "boxesFull": {
                "box_123": {
                  "id":"box_123","name":"细胞库A","folderId":"f_pub","rows":9,"cols":9,
                  "rowLabels":null,"colLabels":null,
                  "vials":{"1-1":{"type":"cell","name":"HepG2","p":"P3","customFieldXYZ":"x"}},
                  "visibility":"public","ownerUsername":""
                }
              },
              "vialUpdatedAt": {"box_123::1-1":"2026-03-01T02:11:00Z"},
              "manifestRevision": 512,
              "indexRevision": 512,
              "indexHash": "abc",
              "remoteUpdatedAt": "2026-11-22T00:00:00Z",
              "announcements": [],
              "preferences": {"recentBoxIds": [], "theme": "light"}
            }
        """.trimIndent()
        val decoded = json.decodeFromString(BootstrapResponse.serializer(), body)
        val box = decoded.boxesFull["box_123"]
        assertNotNull(box)
        assertEquals(9, box!!.rows)
        assertEquals(81, box.capacity)
        assertEquals("HepG2", box.vials["1-1"]?.get("name")?.jsonPrimitive?.content)
        // Unknown record fields are preserved verbatim inside the JsonObject.
        assertEquals("x", box.vials["1-1"]?.get("customFieldXYZ")?.jsonPrimitive?.content)
        assertEquals("2026-03-01T02:11:00Z", decoded.vialUpdatedAt["box_123::1-1"])
        assertEquals(512, decoded.manifestRevision)
    }

    @Test
    fun `placeholder box is flagged and has no geometry`() {
        val body = """
            {
              "ok": true,
              "folders": [],
              "boxesFull": {
                "box_priv": {
                  "id":"box_priv","name":"私人容器","folderId":"f_priv","rows":0,"cols":0,
                  "vials":{},"visibility":"private","ownerUsername":"",
                  "_noAccess":true,"_placeholder":true
                }
              }
            }
        """.trimIndent()
        val decoded = json.decodeFromString(BootstrapResponse.serializer(), body)
        val box = decoded.boxesFull["box_priv"]!!
        assertTrue(box.placeholder)
        assertTrue(box.noAccess)
        assertTrue("placeholder must never be enterable", box.isPlaceholder)
        assertEquals(0, box.capacity)
    }

    @Test
    fun `full box authoritative carries boxData with nested vials`() {
        val body = """
            {
              "ok": true,
              "boxId": "box_123",
              "pos": "1-1",
              "manifestRevision": 513,
              "indexRevision": 513,
              "indexHash": "def",
              "boxMeta": {"boxRev": 42, "contentHash": "h2", "updatedAt": "2026-11-22T01:00:00Z",
                          "file": "boxes/box_123.json"},
              "authoritative": {
                "mode": "full_box",
                "boxData": {
                  "id":"box_123","name":"细胞库A","folderId":"f_pub","rows":9,"cols":9,
                  "vials":{"1-1":{"type":"cell","name":"HepG2","p":"P3"}},
                  "visibility":"public","ownerUsername":""
                },
                "boxVialUpdatedAt": {"1-1":"2026-11-22T01:00:00Z"}
              }
            }
        """.trimIndent()
        val decoded = json.decodeFromString(CommitCellResponse.serializer(), body)
        val authoritative = decoded.authoritative!!
        assertEquals("full_box", authoritative.mode)
        val boxData = authoritative.boxData
        assertNotNull("full_box must decode boxData as a BoxPayload", boxData)
        // This is the assertion that would fail for a Map<String, VialRecord> model.
        assertEquals("HepG2", boxData!!.vials["1-1"]?.get("name")?.jsonPrimitive?.content)
        assertEquals(9, boxData.rows)
        assertEquals(42, decoded.boxMeta.boxRev)
        assertEquals(1, authoritative.boxVialUpdatedAt?.size)
    }

    @Test
    fun `summary ref authoritative has no boxData`() {
        val body = """
            {
              "ok": true,
              "boxId": "box_123",
              "pos": "1-1",
              "manifestRevision": 514,
              "boxMeta": {"boxRev": 43, "contentHash": "h3"},
              "authoritative": {
                "mode": "summary_ref",
                "refreshedBoxShardRef": {"file":"boxes/box_123.json","boxRev":43,
                                         "contentHash":"h3","updatedAt":"2026-11-22T01:00:00Z"},
                "boxSummary": {"boxId":"box_123","boxRev":43,"contentHash":"h3",
                               "updatedAt":"2026-11-22T01:00:00Z"},
                "cellRecord": {"type":"cell","name":"HepG2"}
              }
            }
        """.trimIndent()
        val decoded = json.decodeFromString(CommitCellResponse.serializer(), body)
        val authoritative = decoded.authoritative!!
        assertEquals("summary_ref", authoritative.mode)
        assertNull("summary_ref must not fabricate boxData", authoritative.boxData)
        assertEquals(43, authoritative.boxSummary?.boxRev)
        assertEquals("HepG2", authoritative.cellRecord?.get("name")?.jsonPrimitive?.content)
        assertEquals("boxes/box_123.json", authoritative.refreshedBoxShardRef?.file)
    }

    @Test
    fun `log row omits actor and encodes nulls as absent`() {
        val row = CellChangeLog(
            at = "2026-11-22T05:30:00.000Z",
            action = "take",
            boxId = "box_123",
            boxName = "细胞库A",
            folderId = "f_1",
            folderPath = "液氮区 / 架A",
            pos = "1-1",
            before = Json.parseToJsonElement("""{"type":"cell","name":"HepG2"}""") as JsonObject,
            after = null,
        )
        val encoded = json.encodeToString(CellChangeLog.serializer(), row)
        assertTrue(encoded.contains("\"action\":\"take\""))
        assertTrue(encoded.contains("\"pos\":\"1-1\""))
        // The client never sends actor: the server stamps it from the session.
        assertTrue("actor must not be serialized by the client", !encoded.contains("actor"))
        // explicitNulls=false keeps `after` out entirely, which the server reads as empty.
        assertTrue("null after must be omitted", !encoded.contains("\"after\""))
    }

    @Test
    fun `log append body is keyed cellChangeLogs`() {
        val body = LogAppendBody(
            cellChangeLogs = listOf(
                CellChangeLog(
                    at = "2026-11-22T05:30:00.000Z",
                    action = "store",
                    boxId = "box_123",
                    pos = "1-1",
                    after = Json.parseToJsonElement("""{"name":"HepG2"}""") as JsonObject,
                    batchId = "b_1",
                    batchSize = 3,
                    batchKind = "store",
                ),
            ),
        )
        val encoded = json.encodeToString(LogAppendBody.serializer(), body)
        assertTrue(encoded.startsWith("""{"cellChangeLogs":["""))
        assertTrue(encoded.contains("\"batchId\":\"b_1\""))
        assertTrue(encoded.contains("\"batchSize\":3"))
    }

    @Test
    fun `search response items decode`() {
        val body = """
            {"ok":true,"items":[
              {"boxId":"b1","boxName":"细胞库A","folderId":"f1","folderName":"液氮区",
               "pos":"1-1","name":"HepG2","type":"cell","hasAttachments":false}
            ]}
        """.trimIndent()
        val decoded = json.decodeFromString(SearchResponse.serializer(), body)
        assertEquals(1, decoded.items.size)
        val item = decoded.items.first()
        assertEquals("1-1", item.pos)
        assertEquals("HepG2", item.name)
        assertEquals(false, item.hasAttachments)
    }

    @Test
    fun `commit request serialises expected revision and hash`() {
        // Same configuration as AppContainer.json: encodeDefaults is what guarantees
        // `includeFullBox` reaches the server even when it keeps its default.
        val productionJson = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            explicitNulls = false
            encodeDefaults = true
        }
        val body = CommitCellBody(
            boxId = "box_123",
            pos = "1-1",
            expectedBoxRev = 41,
            expectedContentHash = "abc",
            includeFullBox = false,
            record = Json.parseToJsonElement("""{"type":"cell","name":"HepG2"}""") as JsonObject,
        )
        val encoded = productionJson.encodeToString(CommitCellBody.serializer(), body)
        assertTrue(encoded.contains("\"expectedBoxRev\":41"))
        assertTrue(encoded.contains("\"expectedContentHash\":\"abc\""))
        assertTrue("includeFullBox must be explicit", encoded.contains("\"includeFullBox\":false"))
        assertTrue(encoded.contains("\"boxId\":\"box_123\""))
        assertTrue(encoded.contains("\"pos\":\"1-1\""))
        assertTrue(encoded.contains("\"record\":{"))

        // With explicitNulls = false, a null record is omitted entirely, which is the
        // body the clear path sends.
        val clearBody = productionJson.encodeToString(
            CommitCellBody.serializer(),
            body.copy(record = null),
        )
        assertTrue("a clear must not send a record payload", !clearBody.contains("\"record\""))
    }

    @Test
    fun `unknown server fields do not break decoding`() {
        val body = """
            {"ok":true,"token":"t","webdavReady":true,
             "session":{"username":"a","brandNewField":{"nested":1}},
             "futureTopLevelField":[1,2,3]}
        """.trimIndent()
        val decoded = json.decodeFromString(LoginResponse.serializer(), body)
        assertEquals("a", decoded.session?.username)
    }

    @Test
    fun `box detail response decodes meta and vials`() {
        val body = """
            {
              "ok": true,
              "box": {"id":"box_123","name":"细胞库A","folderId":"f_1","rows":2,"cols":2,
                      "vials":{"2-2":{"type":"cell","name":"X"}},
                      "visibility":"public","ownerUsername":""},
              "folder": {"id":"f_1","name":"液氮区"},
              "summary": {"id":"box_123","sampleCount":1,"capacity":4},
              "boxMeta": {"boxRev":41,"contentHash":"h1","updatedAt":"","file":"boxes/box_123.json"},
              "boxVialUpdatedAt": {"2-2":"2026-03-01T00:00:00Z"},
              "manifest": {"revision":512,"indexHash":"abc"}
            }
        """.trimIndent()
        val decoded = json.decodeFromString(BoxResponse.serializer(), body)
        assertEquals("box_123", decoded.box?.id)
        assertEquals("X", decoded.box?.vials?.get("2-2")?.get("name")?.jsonPrimitive?.content)
        assertEquals(41, decoded.boxMeta?.boxRev)
        assertEquals(512, decoded.manifest?.revision)
        assertEquals("2026-03-01T00:00:00Z", decoded.boxVialUpdatedAt["2-2"])
    }
}
