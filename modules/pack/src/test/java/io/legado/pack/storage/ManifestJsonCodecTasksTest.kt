package io.legado.pack.storage

import io.legado.pack.TestPacks
import io.legado.pack.manifest.ManifestValidationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 重启复载契约：导入后的 manifest 以 canonical JSON 落盘（current.json），
 * 重启经 [ManifestJsonCodec.decode] 重新解析。`tasks` 段若不在编码里，
 * 重启后包任务会静默消失——因此必须逐字段往返。
 */
class ManifestJsonCodecTasksTest {

    @Test
    fun `tasks section round-trips through the canonical json`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = """[
                    {"name":"tick","command":"hello","cron":"*/15 * * * *","description":"定期心跳"},
                    {"name":"daily","command":"hello","cron":"0 8 * * 1-5"}
                ]""",
            ),
        )

        val encoded = ManifestJsonCodec.encode(manifest)
        val decoded = ManifestJsonCodec.decode(encoded, ManifestValidationContext())

        assertEquals(manifest, decoded)
        assertEquals(manifest.tasks, decoded.tasks)
        assertEquals(2, decoded.tasks.size)
        assertEquals("*/15 * * * *", decoded.tasks[0].cron)
        assertEquals("", decoded.tasks[1].description)
    }

    @Test
    fun `manifest without tasks encodes without a tasks field`() {
        val manifest = TestPacks.parseValid(TestPacks.manifestJson())

        val encoded = ManifestJsonCodec.encode(manifest)

        // Canonical output of pre-task packs must stay byte-compatible.
        assertFalse(encoded.contains("\"tasks\""))
        assertEquals(manifest, ManifestJsonCodec.decode(encoded, ManifestValidationContext()))
    }
}