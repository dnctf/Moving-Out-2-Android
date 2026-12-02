package com.dnctf.movingout2.runtime

import java.io.File
import java.io.IOException

/**
 * Deploys native x86-64 DXVK PE modules into the 64-bit Wine prefix.
 * WINEDLLOVERRIDES selects native DLLs, so merely setting DXVK_DLL_PATH is
 * insufficient: Wine must be able to resolve d3d11.dll and dxgi.dll in its
 * normal DLL search path.
 */
object RuntimeDllDeployment {
    private val dxvkDllNames = listOf("d3d11.dll", "dxgi.dll")

    fun deployDxvk(bundleRoot: File, system32: File): List<File> {
        val sourceDirectory = File(bundleRoot, "dxvk/x64")
        if (!sourceDirectory.isDirectory) {
            throw IOException("DXVK x64 directory is missing: ${sourceDirectory.absolutePath}")
        }
        if (!system32.mkdirs() && !system32.isDirectory) {
            throw IOException("Unable to create Wine system32 directory: ${system32.absolutePath}")
        }

        return dxvkDllNames.map { name ->
            val source = File(sourceDirectory, name)
            if (!source.isFile || source.length() <= 0L ||
                !RuntimeBinaryInspector.matches(source, RuntimeBinaryInspector.PE32_PLUS_X86_64)) {
                throw IOException("Required DXVK x64 PE DLL is missing or invalid: ${source.absolutePath}")
            }
            val destination = File(system32, name)
            source.copyTo(destination, overwrite = true)
            if (!destination.isFile || destination.length() != source.length() ||
                !RuntimeBinaryInspector.matches(destination, RuntimeBinaryInspector.PE32_PLUS_X86_64)) {
                throw IOException("DXVK DLL deployment verification failed: ${destination.absolutePath}")
            }
            destination
        }
    }
}
