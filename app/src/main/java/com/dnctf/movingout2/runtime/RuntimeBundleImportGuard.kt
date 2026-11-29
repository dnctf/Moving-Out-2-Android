package com.dnctf.movingout2.runtime

import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Serializes every runtime installation path that mutates the shared
 * native_runtime/bundle, bundle_staging, and bundle_backup directories.
 */
internal object RuntimeBundleImportGuard {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    fun <T> withLock(parent: File, operation: () -> T): T {
        val key = parent.canonicalPath
        val lock = locks.computeIfAbsent(key) { ReentrantLock() }
        if (!lock.tryLock()) {
            throw IOException("Another runtime install/import is already active for ${parent.absolutePath}.")
        }
        try {
            return operation()
        } finally {
            lock.unlock()
        }
    }
}
