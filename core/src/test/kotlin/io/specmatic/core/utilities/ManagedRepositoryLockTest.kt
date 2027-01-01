package io.specmatic.core.utilities

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS

internal class ManagedRepositoryLockTest {
    @TempDir lateinit var root: File
    private val checkout get() = root.resolve("repos/contracts")
    private val lockFile get() = root.resolve("repo-locks/contracts")

    private fun assertCanPrepareOnAnotherThread(directory: File) {
        val result = onWorkerThread { ManagedRepositoryLock.withLock(directory) { "prepared" } }
        assertThat(result).isEqualTo("prepared")
    }

    @Nested
    inner class CheckoutIdentity {
        @ParameterizedTest
        @ValueSource(strings = ["repos/contracts", "./repos/contracts"])
        fun `paths to the same checkout queue behind its owner`(path: String) {
            val results = runQueuedPreparations(checkout, 1) {
                ManagedRepositoryLock.withLock(root.resolve(path)) {
                    "prepared"
                }
            }

            assertThat(results).containsExactly("prepared")
        }

        @ParameterizedTest
        @ValueSource(strings = ["repos/other", "other-workspace/repos/contracts"])
        fun `another checkout can be prepared while the first is locked`(path: String) {
            ManagedRepositoryLock.withLock(checkout) {
                assertCanPrepareOnAnotherThread(root.resolve(path))
            }
        }
    }

    @Nested
    inner class LockLifecycle {
        @Test
        fun `successful preparation returns its result and releases both locks without creating the checkout`() {
            val result = ManagedRepositoryLock.withLock(checkout) { "result" }

            assertThat(lockFile).isFile()
            assertThat(checkout).doesNotExist()
            assertThat(result).isEqualTo("result")
            assertCanPrepareOnAnotherThread(checkout)
        }

        @Test
        fun `failed preparation propagates the failure and releases both locks`() {
            val failure = IllegalStateException("preparation failed")
            val thrown = assertThrows<IllegalStateException> {
                ManagedRepositoryLock.withLock(checkout) { throw failure }
            }

            assertThat(lockFile).isFile()
            assertCanPrepareOnAnotherThread(checkout)
            assertThat(thrown).isSameAs(failure)
        }

        @Test
        fun `failure to acquire the file lock releases the JVM lock`() {
            lockFile.parentFile.mkdirs()
            FileChannel.open(lockFile.toPath(), CREATE, WRITE).use { channel ->
                channel.lock().use {
                    assertThrows<OverlappingFileLockException> {
                        ManagedRepositoryLock.withLock(checkout) {
                            error("Unexpected preparation")
                        }
                    }
                }
            }

            assertCanPrepareOnAnotherThread(checkout)
        }
    }

    @Nested
    inner class CrossProcessCoordination {
        @Test
        fun `another JVM observes exclusion during preparation and acquires the lock after release`() {
            withChildJvm("probe") { child ->
                val responses = child.inputStream.bufferedReader()
                val commands = child.outputStream.bufferedWriter()

                ManagedRepositoryLock.withLock(checkout) {
                    commands.write("probe\n")
                    commands.flush()
                    assertThat(onWorkerThread { responses.readLine() }).isEqualTo("held")
                }

                commands.use { it.write("probe\n") }
                assertThat(onWorkerThread { responses.readLine() }).isEqualTo("available")
            }
        }

        @Test
        fun `managed preparation in another JVM holds the file lock until released`() {
            withChildJvm("prepare") { child ->
                val responses = child.inputStream.bufferedReader()
                assertThat(onWorkerThread { responses.readLine() }).isEqualTo("preparing")
                assertThat(probe(lockFile)).isEqualTo("held")
                child.outputStream.bufferedWriter().use { it.write("release\n") }
            }

            assertThat(probe(lockFile)).isEqualTo("available")
        }

        private fun withChildJvm(mode: String, test: (Process) -> Unit) {
            val java = File(System.getProperty("java.home"), "bin/java")
            val classpath = listOf(LockChild::class.java, ManagedRepositoryLock::class.java, Unit::class.java)
                .map { File(it.protectionDomain.codeSource.location.toURI()).path }
                .distinct().joinToString(File.pathSeparator)

            val child = ProcessBuilder(java.path, "-cp", classpath, LockChild::class.java.name, mode, checkout.path, lockFile.path)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start()

            try {
                test(child)
                check(child.waitFor(10, SECONDS)) { "Child JVM did not finish" }
                assertThat(child.exitValue()).isZero()
            } finally {
                if (child.isAlive) child.destroyForcibly()
                check(child.waitFor(10, SECONDS)) { "Child JVM did not terminate" }
                child.inputStream.close()
                child.outputStream.close()
            }
        }
    }
}

private object LockChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val (mode, checkout, file) = args
        when (mode) {
            "probe" -> while (true) {
                val command = readlnOrNull() ?: break
                check(command == "probe")
                println(probe(File(file)))
            }
            "prepare" -> ManagedRepositoryLock.withLock(File(checkout)) {
                println("preparing")
                check(readln() == "release")
            }
            else -> error("Unknown mode: $mode")
        }
    }
}

private fun probe(file: File): String {
    return FileChannel.open(file.toPath(), WRITE).use { channel ->
        channel.tryLock().use { if (it == null) "held" else "available" }
    }
}

private fun <T> onWorkerThread(action: () -> T): T {
    val task = FutureTask(action)
    Thread(task).apply { isDaemon = true }.start()
    try {
        return task.get(10, SECONDS)
    } finally {
        task.cancel(true)
    }
}

internal fun <T> runQueuedPreparations(checkout: File, count: Int, prepare: () -> T): List<T> {
    val tasks = List(count) { FutureTask(prepare) }
    val workers = tasks.map { Thread(it).apply { isDaemon = true } }
    try {
        ManagedRepositoryLock.withLock(checkout) {
            workers.forEachIndexed { index, worker ->
                worker.start()
                awaitCheckoutLockContention(worker, tasks[index])
            }
        }

        return tasks.map { it.get(10, SECONDS) }
    } finally {
        tasks.forEach { it.cancel(true) }
        workers.forEach { it.join(10_000) }
    }
}

/**
 * Waits until the worker is queued behind a lock held by the current thread.
 * Observing lock ownership avoids relying on elapsed time to determine whether repository preparation is blocked.
 */
private fun awaitCheckoutLockContention(worker: Thread, task: FutureTask<*>) {
    val threads = ManagementFactory.getThreadMXBean()
    val owner = Thread.currentThread().id
    val heldLocks = threads
        .getThreadInfo(longArrayOf(owner), false, true)
        .single()
        .lockedSynchronizers

    val deadline = System.nanoTime() + SECONDS.toNanos(10)
    while (System.nanoTime() < deadline) {
        val waiter = threads.getThreadInfo(worker.id)
        if (waiter?.lockOwnerId == owner && heldLocks.any { it.toString() == waiter.lockName }) return
        if (task.isDone) error("Preparation bypassed the lock: ${task.get()}")
        Thread.sleep(10)
    }

    error("Preparation did not queue behind the checkout lock holder")
}
