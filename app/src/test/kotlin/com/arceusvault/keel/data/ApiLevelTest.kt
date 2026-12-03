package com.arceusvault.keel.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.Instant

/** The places where Keel talks to TrueNAS 25.10 differently from 26+. */
class ApiLevelTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true }

    // Shape of a TrueNAS 25.10 pool.snapshot.query entry: string createtxg, humanized property values.
    private val snapshot25 = """
        {"id": "tank/data@auto-1", "name": "tank/data@auto-1", "pool": "tank", "dataset": "tank/data",
         "snapshot_name": "auto-1", "type": "SNAPSHOT", "createtxg": "12345", "holds": {},
         "properties": {
           "used": {"value": "1.2G", "rawvalue": "1288490188", "parsed": 1288490188, "source": "NONE"},
           "referenced": {"value": "4K", "rawvalue": "4096", "parsed": 4096, "source": "NONE"},
           "creation": {"value": "Tue Dec  1 10:00 2026", "rawvalue": "1796112000", "source": "NONE"}
         }}
    """.trimIndent()

    @Test
    fun `25_10 snapshot entries decode with real numbers`() {
        val s = json.decodeFromString(Snapshot.serializer(), snapshot25)
        assertEquals("tank/data@auto-1", s.name)
        assertEquals(12345L, s.createtxg)
        assertEquals(1288490188L, s.used)
        assertEquals(4096L, s.referenced)
        assertEquals(Instant.ofEpochSecond(1796112000), s.created)
        assertFalse(s.held)
    }

    @Test
    fun `25_10 snapshot filters`() {
        assertEquals(JsonArray(emptyList()), snapshotFilters25(null, false))
        assertEquals("""[["dataset","=","tank/data"]]""", snapshotFilters25("tank/data", false).toString())
        assertEquals(
            """[["OR",[["dataset","=","tank/data"],["dataset","^","tank/data/"]]]]""",
            snapshotFilters25("tank/data", true).toString(),
        )
    }

    @Test
    fun `snapshot actions use pool_snapshot on 25_10`() {
        val create = Actions.snapshotCreate("tank/data", "manual", false, ApiLevel.V25_10)
        assertEquals("pool.snapshot.create", create.method)
        assertEquals(
            """[{"dataset":"tank/data","name":"manual","recursive":false}]""",
            create.params.toString(),
        )
        val destroy = Actions.snapshotDestroy("tank/data@manual", ApiLevel.V25_10)
        assertEquals("pool.snapshot.delete", destroy.method)
        assertEquals(JsonArray(listOf(JsonPrimitive("tank/data@manual"))), destroy.params)
        val rollback = Actions.snapshotRollback("tank/data@manual", ApiLevel.V25_10)
        assertEquals("pool.snapshot.rollback", rollback.method)
        assertEquals("""["tank/data@manual",{}]""", rollback.params.toString())
    }

    @Test
    fun `snapshot actions keep zfs_resource on 26 and later`() {
        assertEquals("zfs.resource.snapshot.create", Actions.snapshotCreate("tank/data", "manual", false).method)
        val destroy = Actions.snapshotDestroy("tank/data@manual")
        assertEquals("zfs.resource.snapshot.destroy", destroy.method)
        assertEquals(JsonArray(listOf(buildJsonObject { put("path", "tank/data@manual") })), destroy.params)
        assertEquals("zfs.resource.snapshot.rollback", Actions.snapshotRollback("tank/data@manual").method)
    }

    @Test
    fun `25_10 containers come from virt_instance`() {
        val entries = json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(VirtInstance25.serializer()),
            """[{"id": "web", "name": "web", "type": "CONTAINER", "status": "RUNNING", "autostart": true,
                 "cpu": null, "memory": null, "environment": {}, "aliases": [], "image": {}}]""",
        )
        val c = entries.single().toContainer()
        assertEquals("web", c.name)
        assertEquals("RUNNING", c.state)
        assertEquals(true, c.autostart)
    }

    @Test
    fun `container actions use virt_instance by name on 25_10`() {
        val start = Actions.containerStart(0, "web", ApiLevel.V25_10)
        assertEquals("virt.instance.start", start.method)
        assertEquals("""["web"]""", start.params.toString())
        assertEquals(listOf("VIRT_INSTANCE_WRITE"), start.roles)
        val stop = Actions.containerStop(0, "web", ApiLevel.V25_10)
        assertEquals("virt.instance.stop", stop.method)
        assertEquals("""["web",{"timeout":30,"force":false}]""", stop.params.toString())
        assertEquals("container.start", Actions.containerStart(4, "web").method)
        assertEquals("""[4,{"force_after_timeout":true}]""", Actions.containerStop(4, "web").params.toString())
    }
}
