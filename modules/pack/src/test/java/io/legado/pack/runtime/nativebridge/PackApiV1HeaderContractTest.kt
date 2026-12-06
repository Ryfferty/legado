package io.legado.pack.runtime.nativebridge

import io.legado.pack.api.PackNativeAbiV1
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM-side textual contract of the C header: the deviceProfile extension of
 * `pack_host_api_v1` is tail-appended only, the ABI version stays 1 and the
 * bridge keeps passing `sizeof` — the structural half of the backward
 * compatibility proof. The behavioral halves (old prebuilt library reload,
 * new library red card on a stale host) run on the device: the smoke
 * executable and the batch gate's pack connected tests.
 */
class PackApiV1HeaderContractTest {

    private fun headerText(): String {
        val file = File("src/main/cpp/pack_api_v1.h")
        assertTrue("pack_api_v1.h must be readable from the module dir", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    private fun structBody(header: String, struct: String): String {
        val start = header.indexOf("typedef struct $struct")
        assertTrue("$struct must exist", start >= 0)
        val end = header.indexOf("} $struct;", start)
        assertTrue("$struct must be closed", end > start)
        return header.substring(start, end)
    }

    @Test
    fun `abi version stays one and the entry symbol is unchanged`() {
        val header = headerText()
        assertTrue(header.contains("#define PACK_NATIVE_ABI_VERSION 1"))
        assertTrue(header.contains("#define PACK_NATIVE_ENTRY_SYMBOL \"pack_get_api_v1\""))
    }

    @Test
    fun `host api members are tail-appended after log without reordering`() {
        val body = structBody(headerText(), "pack_host_api_v1")
        // Declaration order: the two pre-extension members first, the device
        // callback strictly after log. Reordering or removing any member
        // breaks the old-library compatibility contract.
        val declarations = listOf(
            "uint32_t struct_size;",
            "void *host;",
            "(*log)(",
            "(*get_device_property)(",
        )
        var cursor = -1
        for (declaration in declarations) {
            val index = body.indexOf(declaration)
            assertTrue("'$declaration' must be declared in pack_host_api_v1", index >= 0)
            assertTrue("'$declaration' must come after the previous member", index > cursor)
            cursor = index
        }
        assertEquals(body.lastIndexOf("(*get_device_property)("), cursor)
    }

    @Test
    fun `device property result codes are defined`() {
        val header = headerText()
        assertTrue(header.contains("#define PACK_DEVICE_PROPERTY_OK 0"))
        assertTrue(header.contains("#define PACK_DEVICE_PROPERTY_UNAVAILABLE 1"))
        assertTrue(header.contains("#define PACK_DEVICE_PROPERTY_ERR_INVALID (-1)"))
        assertTrue(header.contains("#define PACK_DEVICE_PROPERTY_ERR_OVERFLOW (-2)"))
    }

    @Test
    fun `bridge binds the extended host api with sizeof and installs the callback`() {
        val bridge = File("src/main/cpp/pack_jni_bridge.cpp")
        assertTrue("pack_jni_bridge.cpp must be readable from the module dir", bridge.isFile)
        val text = bridge.readText(Charsets.UTF_8)
        // struct_size always reflects the current (extended) header size, so a
        // library compiled against the older smaller struct still passes its
        // `host->struct_size < sizeof(old)` guard and only reads `log`.
        assertTrue(text.contains("library->host.struct_size = sizeof(pack_host_api_v1)"))
        // The callback is only installed when a device sink was bound.
        assertTrue(text.contains("library->host.get_device_property = device_property;"))
    }

    @Test
    fun `kotlin abi constants mirror the header version`() {
        assertEquals(1, PackNativeAbiV1.ABI_VERSION)
    }
}
