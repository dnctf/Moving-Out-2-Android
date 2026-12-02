package com.dnctf.movingout2.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class RuntimeDllDeploymentTest {
    @Test
    fun deploysBothValidatedX64DxvkDllsToWineSystem32() {
        val root = Files.createTempDirectory("dxvk-deploy").toFile()
        try {
            val source = File(root, "dxvk/x64").apply { mkdirs() }
            val system32 = File(root, "prefix/drive_c/windows/system32")
            val d3d11 = validX64Pe().also { File(source, "d3d11.dll").writeBytes(it) }
            val dxgi = validX64Pe().also { File(source, "dxgi.dll").writeBytes(it) }

            val deployed = RuntimeDllDeployment.deployDxvk(root, system32)

            assertEquals(setOf("d3d11.dll", "dxgi.dll"), deployed.map { it.name }.toSet())
            assertArrayEquals(d3d11, File(system32, "d3d11.dll").readBytes())
            assertArrayEquals(dxgi, File(system32, "dxgi.dll").readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsMissingOrInvalidDxvkDlls() {
        val root = Files.createTempDirectory("dxvk-invalid").toFile()
        try {
            File(root, "dxvk/x64").mkdirs()
            File(root, "dxvk/x64/d3d11.dll").writeBytes(byteArrayOf(1, 2, 3))
            assertThrows(java.io.IOException::class.java) {
                RuntimeDllDeployment.deployDxvk(root, File(root, "prefix/system32"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun validX64Pe(): ByteArray {
        val bytes = ByteArray(0x80 + 24 + 0xF0 + 40)
        bytes[0] = 'M'.code.toByte()
        bytes[1] = 'Z'.code.toByte()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0x3c, 0x80)
        buffer.position(0x80)
        buffer.put(byteArrayOf('P'.code.toByte(), 'E'.code.toByte(), 0, 0))
        buffer.putShort(0x8664.toShort())
        buffer.putShort(1)
        buffer.position(0x80 + 20)
        buffer.putShort(0xF0.toShort())
        buffer.position(0x80 + 24)
        buffer.putShort(0x20b.toShort())
        return bytes
    }
}
