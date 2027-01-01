package io.specmatic.core.utilities

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Serializes managed repository preparation across threads and JVM processes sharing the same checkout.
 *
 * Locks are scoped to individual checkouts, allowing unrelated repositories to be prepared concurrently.
 * The lock protects repository preparation, not subsequent consumption of contract files.
 */
internal object ManagedRepositoryLock {
    // FileChannel throws OverlappingFileLockException rather than waiting when the same JVM already holds the lock.
    // Retain JVM locks to ensure existing and future callers share the same lock.
    private val jvmLocks = ConcurrentHashMap<File, ReentrantLock>()

    fun <T> withLock(checkout: File, prepare: () -> T): T {
        val repository = checkout.canonicalFile
        val jvmLock = jvmLocks.computeIfAbsent(repository) { ReentrantLock() }
        return jvmLock.withLock { withFileLock(repository, prepare) }
    }

    private fun <T> withFileLock(repository: File, prepare: () -> T): T {
        // Keep lock files outside the checkout so they survive clean-up and re-cloning.
        val lockDirectory = repository.parentFile.resolveSibling("repo-locks")
        val lockFile = lockDirectory.resolve(repository.name).toPath()
        Files.createDirectories(lockDirectory.toPath())

        // Never delete the lock file on release.
        // Otherwise, competing processes could acquire locks on different files at the same path.
        FileChannel.open(lockFile, CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use {
                return prepare()
            }
        }
    }
}
