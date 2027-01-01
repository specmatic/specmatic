package io.specmatic.core.utilities

import io.specmatic.core.Configuration
import io.specmatic.core.SpecmaticConfigV1V2Common
import io.specmatic.core.Source
import io.specmatic.core.SourceProvider
import io.specmatic.core.config.v2.SpecExecutionConfig
import io.mockk.*
import io.specmatic.core.git.NonZeroExitError
import io.specmatic.core.git.SystemGit
import io.specmatic.core.pattern.ContractException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.util.UUID
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GitRepoTest {
    @Nested
    inner class CloneBehavior {
        @Test
        fun `fresh explicit branch clone is shallow and loads its contracts`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            git(remote.seed, "tag", "feature-tip", "feature")
            git(remote.seed, "push", "origin", "refs/tags/feature-tip:refs/tags/feature-tip")
            val workingDirectory = tempDir.resolve("consumer")

            val contracts = gitRepo(remote, "feature").load(workingDirectory)
            val checkout = managedCheckout(workingDirectory, remote.url)

            assertThat(contracts.single().readText()).isEqualTo("feature contract")
            assertThat(git(checkout, "branch", "--show-current").trim()).isEqualTo("feature")
            assertThat(git(checkout, "rev-parse", "--is-shallow-repository").trim()).isEqualTo("true")
            assertThat(git(checkout, "for-each-ref", "--format=%(refname)", "refs/tags").trim()).isEmpty()
            assertThat(git(checkout, "for-each-ref", "--format=%(refname)", "refs/remotes/origin").lines().filter(String::isNotBlank))
                .containsExactly("refs/remotes/origin/feature")
        }

        @Test
        fun `fresh clone without a branch uses the remote default and is shallow`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")

            val contracts = gitRepo(remote).load(workingDirectory)
            val checkout = managedCheckout(workingDirectory, remote.url)

            assertThat(contracts.single().readText()).isEqualTo("main contract")
            assertThat(git(checkout, "branch", "--show-current").trim()).isEqualTo("main")
            assertThat(git(checkout, "rev-parse", "--is-shallow-repository").trim()).isEqualTo("true")
        }

        @Test
        fun `branch takes precedence over a same-named tag`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            git(remote.seed, "tag", "release", "main")
            git(remote.seed, "checkout", "-b", "release")
            remote.seed.resolve("contract.txt").writeText("release branch contract")
            commit(remote.seed, "contract.txt", "release branch")
            git(remote.seed, "push", "-u", "origin", "refs/heads/release:refs/heads/release")
            git(remote.seed, "push", "origin", "refs/tags/release:refs/tags/release")

            val workingDirectory = tempDir.resolve("consumer")
            val contracts = gitRepo(remote, "release").load(workingDirectory)
            assertThat(contracts.single().readText()).isEqualTo("release branch contract")
            assertThat(git(managedCheckout(workingDirectory, remote.url), "branch", "--show-current").trim()).isEqualTo("release")
        }

        @Test
        fun `fresh clone fails when only a same-named tag exists`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            git(remote.seed, "tag", "tag-only", "main")
            git(remote.seed, "push", "origin", "refs/tags/tag-only:refs/tags/tag-only")

            val failure = assertThrows<ContractException> {
                gitRepo(remote, "tag-only").load(tempDir.resolve("consumer"))
            }
            assertThat(failure.message).contains("must exist as a remote branch")
        }

        @Test
        fun `fresh clone fails when the requested branch and tag do not exist`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val failure = assertThrows<ContractException> {
                gitRepo(remote, "missing-branch").load(tempDir.resolve("consumer"))
            }

            assertThat(failure.message).contains("Remote branch missing-branch not found")
        }

        @Test
        fun `fresh clone can reuse an existing empty managed directory`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)

            checkout.mkdirs()
            val contracts = gitRepo(remote, "main").load(workingDirectory)

            assertThat(contracts.single().readText()).isEqualTo("main contract")
            assertThat(git(checkout, "rev-parse", "--is-shallow-repository").trim()).isEqualTo("true")
        }

        @Test
        fun `contract path metadata is preserved when loading contracts`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val entry = ContractSourceEntry("contract.txt", baseUrl = "http://example.test", supportingInterface = true)

            val repo = GitRepo(remote.url, "main", listOf(entry), emptyList(), "git")
            val contract = repo.loadContracts({ it.testContracts }, tempDir.resolve("consumer").absolutePath, "").single()

            assertThat(contract.baseUrl).isEqualTo("http://example.test")
            assertThat(contract.supportingInterface).isTrue()
        }
    }

    @Nested
    inner class SynchronizationBehavior {
        @Test
        fun `concurrent loads of the same shallow checkout succeed`(@TempDir root: File) {
            val remote = remoteRepository(root)
            val workingDirectory = root.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)

            updateRemoteMain(remote, "latest contract")
            gitRepo(remote, "main").load(workingDirectory)
            assertThat(checkout.resolve(".git/shallow")).isFile()

            val callerCount = 4
            val barrier = CyclicBarrier(callerCount)
            val executor = Executors.newFixedThreadPool(callerCount) { task ->
                Thread(task).apply { isDaemon = true }
            }

            try {
                val loads = List(callerCount) {
                    executor.submit(Callable {
                        val repo = gitRepo(remote, "main")
                        // Release all callers together to encourage overlapping fetches.
                        barrier.await(10, TimeUnit.SECONDS)
                        repo.load(workingDirectory).single()
                    })
                }

                val contracts = loads.map { it.get(30, TimeUnit.SECONDS) }
                assertThat(contracts).containsExactlyElementsOf(List(callerCount) { checkout.resolve("contract.txt") })
                assertThat(checkout.resolve("contract.txt").readText()).isEqualTo("latest contract")
            } finally {
                executor.shutdown()
                if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                    executor.shutdownNow()
                    error("Concurrent repository loads did not finish")
                }
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = [false, true])
        fun `independent loads wait for the checkout lock and load the latest contract`(existing: Boolean, @TempDir root: File) {
            val remote = remoteRepository(root)
            val working = root.resolve("consumer")

            val checkout = managedCheckout(working, remote.url)
            if (existing) gitRepo(remote, "main").load(working)
            updateRemoteMain(remote, "latest")

            val loads = runQueuedPreparations(checkout, 2) {
                gitRepo(remote, "main").load(working).single()
            }

            assertThat(loads.first().readText()).isEqualTo("latest")
            assertThat(loads).containsExactlyInAnyOrder(
                checkout.resolve("contract.txt"),
                checkout.resolve("contract.txt"),
            )
        }

        @Test
        fun `repeated loads reuse checkout and observe remote advances`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")

            val repo = gitRepo(remote, "main")
            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")

            val checkout = managedCheckout(workingDirectory, remote.url)
            git(checkout, "config", "specmatictest.reusedcheckout", "preserved")
            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")
            assertThat(git(checkout, "config", "--local", "specmatictest.reusedcheckout").trim()).isEqualTo("preserved")

            updateRemoteMain(remote, "remote advance")
            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("remote advance")
            assertThat(managedCheckout(workingDirectory, remote.url)).isEqualTo(checkout)
            assertThat(git(checkout, "config", "--local", "specmatictest.reusedcheckout").trim()).isEqualTo("preserved")
        }

        @Test
        fun `configured branch switches reuse checkout and removing branch selects remote default`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)

            assertThat(gitRepo(remote, "main").load(workingDirectory).single().readText()).isEqualTo("main contract")
            git(checkout, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
            git(checkout, "config", "specmatictest.reusedcheckout", "preserved")

            assertThat(gitRepo(remote, "feature").load(workingDirectory).single().readText()).isEqualTo("feature contract")
            assertThat(git(checkout, "config", "--local", "specmatictest.reusedcheckout").trim()).isEqualTo("preserved")
            assertThat(git(checkout, "branch", "--show-current").trim()).isEqualTo("feature")

            assertThat(gitRepo(remote).load(workingDirectory).single().readText()).isEqualTo("main contract")
            assertThat(git(checkout, "config", "--local", "specmatictest.reusedcheckout").trim()).isEqualTo("preserved")
            assertThat(git(checkout, "branch", "--show-current").trim()).isEqualTo("main")
        }

        @Test
        fun `existing full clone with relative origin is reused shallow and updated`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val cloneWorkingDirectory = workingDirectory.resolve("repos")
            val relativeRepositoryPath = remote.directory.relativeTo(cloneWorkingDirectory).path
            val checkout = managedCheckout(workingDirectory, relativeRepositoryPath)

            checkout.parentFile.mkdirs()
            git(cloneWorkingDirectory.apply { mkdirs() }, "clone", relativeRepositoryPath, checkout.absolutePath)
            git(checkout, "config", "specmatictest.reusedcheckout", "preserved")

            val originUrl = git(checkout, "remote", "get-url", "origin").trim().replace('\\', '/')
            assertThat(originUrl).contains("/../../")
            assertThat(git(checkout, "rev-parse", "--is-shallow-repository").trim()).isEqualTo("false")
            updateRemoteMain(remote, "relative origin advance")

            val repo = GitRepo(relativeRepositoryPath, "main", listOf(ContractSourceEntry("contract.txt")), emptyList(), "git")
            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("relative origin advance")
            assertThat(git(checkout, "rev-parse", "--is-shallow-repository").trim()).isEqualTo("true")
            assertThat(git(checkout, "config", "--local", "specmatictest.reusedcheckout").trim()).isEqualTo("preserved")
        }

        @Test
        fun `missing remote branch fails without loading stale contracts`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)
            assertThat(gitRepo(remote, "main").load(workingDirectory).single().readText()).isEqualTo("main contract")

            assertThrows<NonZeroExitError> { gitRepo(remote, "missing/branch").load(workingDirectory) }
            assertThat(checkout.resolve("contract.txt").readText()).isEqualTo("main contract")
        }

        @Test
        fun `missing origin head causes a default branch re-clone`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)
            assertThat(gitRepo(remote, "feature").load(workingDirectory).single().readText()).isEqualTo("feature contract")
            git(checkout, "config", "specmatictest.discardeddefaultref", "discarded-by-reclone")
            val readOnlyFile = checkout.resolve("read-only.txt").apply { writeText("remove during re-clone") }
            assertThat(readOnlyFile.setWritable(false)).isTrue()
            git(checkout, "update-ref", "-d", "refs/remotes/origin/HEAD")

            assertThat(gitRepo(remote).load(workingDirectory).single().readText()).isEqualTo("main contract")
            assertThat(git(checkout, "branch", "--show-current").trim()).isEqualTo("main")
            assertThat(git(checkout, "symbolic-ref", "refs/remotes/origin/HEAD").trim()).isEqualTo("refs/remotes/origin/main")
            assertThat(git(checkout, "config", "--local", "--list")).doesNotContain("specmatictest.discardeddefaultref")
            assertThat(readOnlyFile).doesNotExist()
        }

        @Test
        fun `dangling origin head to a missing branch fails without changing the checkout`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)
            assertThat(gitRepo(remote, "feature").load(workingDirectory).single().readText()).isEqualTo("feature contract")
            git(checkout, "config", "specmatictest.danglingdefaultref", "preserved")
            git(checkout, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/missing")

            assertThrows<NonZeroExitError> { gitRepo(remote).load(workingDirectory) }

            assertThat(checkout.resolve("contract.txt").readText()).isEqualTo("feature contract")
            assertThat(git(checkout, "branch", "--show-current").trim()).isEqualTo("feature")
            assertThat(git(checkout, "symbolic-ref", "refs/remotes/origin/HEAD").trim()).isEqualTo("refs/remotes/origin/missing")
            assertThat(git(checkout, "config", "--local", "specmatictest.danglingdefaultref").trim()).isEqualTo("preserved")
        }

        @Test
        fun `dangling origin head to an existing branch is repaired by fetch without recloning`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = gitRepo(remote)
            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")
            val checkout = managedCheckout(workingDirectory, remote.url)
            git(checkout, "config", "specmatictest.danglingdefaultref", "preserved")
            git(checkout, "update-ref", "-d", "refs/remotes/origin/main")

            updateRemoteMain(remote, "default branch fetched again")
            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("default branch fetched again")

            assertThat(git(checkout, "show-ref", "--verify", "refs/remotes/origin/main").trim())
                .contains("refs/remotes/origin/main")
            assertThat(git(checkout, "config", "--local", "specmatictest.danglingdefaultref").trim()).isEqualTo("preserved")
            assertThat(git(checkout, "branch", "--show-current").trim()).isEqualTo("main")
        }

        @Test
        fun `local checkout failure recovers by re-cloning`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = gitRepo(remote, "main")
            repo.load(workingDirectory)
            val checkout = managedCheckout(workingDirectory, remote.url)
            git(checkout, "config", "specmatictest.checkoutrecovery", "discard-on-reclone")

            val originalGitCommand = Configuration.gitCommand
            Configuration.gitCommand = gitCommandFailing(tempDir, "checkout")
            try {
                assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")
            } finally {
                Configuration.gitCommand = originalGitCommand
            }

            assertThat(git(checkout, "config", "--local", "--list")).doesNotContain("specmatictest.checkoutrecovery")
            assertThat(git(checkout, "branch", "--show-current").trim()).isEqualTo("main")
        }

        @Test
        fun `local cleanup failure recovers by re-cloning`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = gitRepo(remote, "main")
            repo.load(workingDirectory)
            val checkout = managedCheckout(workingDirectory, remote.url)
            git(checkout, "config", "specmatictest.cleanuprecovery", "discard-on-reclone")

            val originalGitCommand = Configuration.gitCommand
            Configuration.gitCommand = gitCommandFailing(tempDir, "clean")
            try {
                assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")
            } finally {
                Configuration.gitCommand = originalGitCommand
            }

            assertThat(git(checkout, "config", "--local", "--list")).doesNotContain("specmatictest.cleanuprecovery")
            assertThat(git(checkout, "status", "--porcelain").trim()).isEmpty()
        }

        @Test
        fun `failed local recovery reports original and clone failures`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = gitRepo(remote, "main")
            repo.load(workingDirectory)
            val originalGitCommand = Configuration.gitCommand
            Configuration.gitCommand = gitCommandFailing(tempDir, "checkout", failClone = true)
            try {
                val failure = assertThrows<ContractException> { repo.load(workingDirectory) }
                assertThat(failure.message)
                    .contains("injected checkout failure")
                    .contains("injected clone failure")
                assertThat(failure.cause?.message).contains("injected clone failure")
                assertThat(failure.suppressed).anySatisfy { suppressed ->
                    assertThat(suppressed.message).contains("injected checkout failure")
                }
            } finally {
                Configuration.gitCommand = originalGitCommand
            }
        }

        @Test
        fun `reclone recovery does not follow a symbolic link during deletion`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = gitRepo(remote, "main")
            repo.load(workingDirectory)
            val checkout = managedCheckout(workingDirectory, remote.url)
            val outside = tempDir.resolve("outside").apply { mkdirs() }
            val externalFile = outside.resolve("preserve.txt").apply { writeText("external data") }
            try {
                Files.createSymbolicLink(checkout.resolve("external-link").toPath(), outside.toPath())
            } catch (_: Exception) {
                assumeTrue(false, "Symbolic links are unavailable in this environment")
            }

            val originalGitCommand = Configuration.gitCommand
            val linkObservedBeforeRecovery = tempDir.resolve("link-observed-before-recovery")
            Configuration.gitCommand = gitCommandFailing(
                tempDir,
                "clean",
                symlinkToObserve = checkout.resolve("external-link"),
                observationMarker = linkObservedBeforeRecovery
            )
            try {
                assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")
            } finally {
                Configuration.gitCommand = originalGitCommand
            }

            assertThat(linkObservedBeforeRecovery).exists()
            assertThat(checkout.resolve("external-link")).doesNotExist()
            assertThat(externalFile.readText()).isEqualTo("external data")
        }

        @Test
        fun `default branch names containing slash are resolved completely`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            git(remote.seed, "checkout", "-b", "team/platform/main")
            remote.seed.resolve("contract.txt").writeText("nested default contract")
            commit(remote.seed, "contract.txt", "nested default")
            git(remote.seed, "push", "-u", "origin", "team/platform/main")
            git(remote.directory.parentFile, "--git-dir=${remote.directory.absolutePath}", "symbolic-ref", "HEAD", "refs/heads/team/platform/main")

            val workingDirectory = tempDir.resolve("consumer")
            assertThat(gitRepo(remote).load(workingDirectory).single().readText()).isEqualTo("nested default contract")
            val checkout = managedCheckout(workingDirectory, remote.url)
            assertThat(git(checkout, "branch", "--show-current").trim()).isEqualTo("team/platform/main")
            git(checkout, "config", "specmatictest.nesteddefaultbranch", "preserved")

            remote.seed.resolve("contract.txt").writeText("nested default advance")
            commit(remote.seed, "contract.txt", "nested default advance")
            git(remote.seed, "push", "origin", "team/platform/main")

            assertThat(gitRepo(remote).load(workingDirectory).single().readText()).isEqualTo("nested default advance")
            assertThat(git(checkout, "branch", "--show-current").trim()).isEqualTo("team/platform/main")
            assertThat(git(checkout, "config", "--local", "specmatictest.nesteddefaultbranch").trim()).isEqualTo("preserved")
        }

        @Test
        fun `plain local repository path produces a shallow clone`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = GitRepo(remote.directory.absolutePath, "main", listOf(ContractSourceEntry("contract.txt")), emptyList(), "git")

            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")
            assertThat(git(managedCheckout(workingDirectory, remote.directory.absolutePath), "rev-parse", "--is-shallow-repository").trim()).isEqualTo("true")
        }

        @Test
        fun `relative local repository path produces a shallow clone`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val cloneWorkingDirectory = workingDirectory.resolve("repos")
            val relativeRepositoryPath = remote.directory.relativeTo(cloneWorkingDirectory).path
            val repo = GitRepo(relativeRepositoryPath, "main", listOf(ContractSourceEntry("contract.txt")), emptyList(), "git")

            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")
            val checkout = managedCheckout(workingDirectory, relativeRepositoryPath)
            assertThat(git(checkout, "rev-parse", "--is-shallow-repository").trim()).isEqualTo("true")
            git(checkout, "config", "specmatictest.relativeorigin", "preserved")

            updateRemoteMain(remote, "relative path remote advance")
            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("relative path remote advance")
            assertThat(git(checkout, "config", "--local", "specmatictest.relativeorigin").trim()).isEqualTo("preserved")
        }

        @Test
        fun `match-branch configuration loads contracts from the derived branch`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val matchedBranch = "ci-derived-match-branch"
            git(remote.seed, "checkout", "-B", matchedBranch, "main")
            remote.seed.resolve("contract.txt").writeText("match-derived contract")
            commit(remote.seed, "contract.txt", "match-derived contract")
            git(remote.seed, "push", "--force", "-u", "origin", matchedBranch)

            val config = SpecmaticConfigV1V2Common(
                sources = listOf(
                    Source(
                        provider = SourceProvider.git,
                        repository = remote.url,
                        branch = "main",
                        test = listOf(SpecExecutionConfig.StringValue("contract.txt")),
                        matchBranch = true
                    )
                )
            )

            mockkConstructor(SystemGit::class)
            val repo = try {
                every { anyConstructed<SystemGit>().getCurrentBranchForMatchBranch() } returns matchedBranch
                config.loadSources().single() as GitRepo
            } finally {
                unmockkConstructor(SystemGit::class)
            }

            assertThat(repo.branchName).isEqualTo(matchedBranch)
            assertThat(repo.load(tempDir.resolve("consumer")).single().readText()).isEqualTo("match-derived contract")
        }

        @Test
        fun `synchronization removes untracked nested git repositories`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = gitRepo(remote, "main")
            repo.load(workingDirectory)
            val nested = managedCheckout(workingDirectory, remote.url).resolve("nested-repository")
            git(nested.parentFile, "init", nested.absolutePath)
            nested.resolve("valuable.txt").writeText("disposable nested contents")

            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")
            assertThat(nested).doesNotExist()
        }

        @Test
        fun `synchronization discards local-only commits`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = gitRepo(remote, "main")

            repo.load(workingDirectory)
            val checkout = managedCheckout(workingDirectory, remote.url)
            checkout.resolve("contract.txt").writeText("local-only commit")
            commit(checkout, "contract.txt", "local-only")

            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")
            assertThat(git(checkout, "rev-parse", "HEAD").trim()).isEqualTo(git(remote.seed, "rev-parse", "main").trim())
        }

        @Test
        fun `synchronization resolves diverged histories to the remote tip`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = gitRepo(remote, "main")

            repo.load(workingDirectory)
            val checkout = managedCheckout(workingDirectory, remote.url)
            checkout.resolve("contract.txt").writeText("local divergence")
            commit(checkout, "contract.txt", "local divergence")
            updateRemoteMain(remote, "remote divergence")

            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("remote divergence")
            assertThat(git(checkout, "rev-parse", "HEAD").trim()).isEqualTo(git(remote.seed, "rev-parse", "main").trim())
        }

        @Test
        fun `synchronization follows force-pushed history`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = gitRepo(remote, "main")

            repo.load(workingDirectory)
            val checkout = managedCheckout(workingDirectory, remote.url)
            git(checkout, "config", "specmatictest.forcepushcheckout", "preserved")

            git(remote.seed, "checkout", "--orphan", "rewritten-main")
            git(remote.seed, "rm", "-rf", ".")

            remote.seed.resolve("contract.txt").writeText("rewritten remote")
            remote.seed.resolve("support.txt").writeText("rewritten support")
            remote.seed.resolve(".gitignore").writeText("ignored.txt\n")

            git(remote.seed, "add", ".")
            git(remote.seed, "commit", "-m", "rewritten history")
            git(remote.seed, "push", "--force", "origin", "rewritten-main:main")

            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("rewritten remote")
            assertThat(git(checkout, "rev-parse", "HEAD").trim()).isEqualTo(git(remote.seed, "rev-parse", "HEAD").trim())
            assertThat(git(checkout, "config", "--local", "specmatictest.forcepushcheckout").trim()).isEqualTo("preserved")
        }

        @Test
        fun `synchronization discards tracked staged untracked and ignored changes`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val repo = gitRepo(remote, "main")

            repo.load(workingDirectory)
            val checkout = managedCheckout(workingDirectory, remote.url)
            git(checkout, "config", "specmatictest.dirtycheckout", "preserved")
            checkout.resolve("contract.txt").writeText("unstaged modification")
            checkout.resolve("support.txt").writeText("staged modification")

            git(checkout, "add", "support.txt")
            checkout.resolve("untracked.txt").writeText("untracked")
            checkout.resolve("ignored.txt").writeText("ignored")

            val contracts = repo.load(workingDirectory)
            assertThat(contracts.single().readText()).isEqualTo("main contract")
            assertThat(checkout.resolve("support.txt").readText()).isEqualTo("main support")
            assertThat(checkout.resolve("untracked.txt")).doesNotExist()
            assertThat(checkout.resolve("ignored.txt")).doesNotExist()
            assertThat(git(checkout, "status", "--porcelain").trim()).isEmpty()
            assertThat(git(checkout, "config", "--local", "specmatictest.dirtycheckout").trim()).isEqualTo("preserved")
        }

        @Test
        fun `fetch failure does not return stale contract data`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")

            val repo = gitRepo(remote, "main")
            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")

            val checkout = managedCheckout(workingDirectory, remote.url)
            git(tempDir, "--git-dir=${remote.directory.absolutePath}", "update-ref", "-d", "refs/heads/main")
            git(checkout, "config", "specmatictest.fetchfailure", "preserved")

            assertThrows<NonZeroExitError> { repo.load(workingDirectory) }
            assertThat(checkout.resolve("contract.txt").readText()).isEqualTo("main contract")
            assertThat(git(checkout, "config", "--local", "specmatictest.fetchfailure").trim()).isEqualTo("preserved")
        }
    }

    @Nested
    inner class OwnershipAndPrecedence {
        @Test
        fun `remote identity accepts a configured insteadOf alias`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)
            git(tempDir, "clone", remote.url, checkout.absolutePath)
            git(checkout, "remote", "set-url", "origin", "alias:/contracts.git")
            git(checkout, "config", "url.${fileUri(remote.directory.parentFile)}/.insteadOf", "alias:/")
            assertThat(git(checkout, "remote", "get-url", "origin").trim()).isNotEqualTo("alias:/contracts.git")

            val repo = GitRepo("alias:/contracts.git", "main", listOf(ContractSourceEntry("contract.txt")), emptyList(), "git")
            assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("main contract")
        }

        @Test
        fun `remote identity rejects a mismatching first origin URL even if another matches`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val otherRemote = remoteRepository(tempDir.resolve("other").apply { mkdirs() })
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)
            git(tempDir, "clone", remote.url, checkout.absolutePath)
            git(checkout, "remote", "set-url", "origin", otherRemote.url)
            git(checkout, "remote", "set-url", "--add", "origin", remote.url)

            val failure = assertThrows<ContractException> { gitRepo(remote, "main").load(workingDirectory) }
            assertThat(failure.message).contains("does not match its configured remote")
            assertThat(checkout.resolve("contract.txt").readText()).isEqualTo("main contract")
        }

        @Test
        fun `remote identity accepts an additional origin URL after the fetch destination`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val otherRemote = remoteRepository(tempDir.resolve("other").apply { mkdirs() })
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)
            git(tempDir, "clone", remote.url, checkout.absolutePath)
            git(checkout, "remote", "set-url", "--add", "origin", otherRemote.url)
            assertThat(gitRepo(remote, "main").load(workingDirectory).single().readText()).isEqualTo("main contract")
        }

        @Test
        fun `managed checkout with a different remote is left untouched`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)
            checkout.mkdirs()

            git(checkout, "init", "-b", "main")
            git(checkout, "config", "user.name", "Specmatic Tests")
            git(checkout, "config", "user.email", "specmatic-tests@example.com")

            checkout.resolve("contract.txt").writeText("owned by another repository")
            commit(checkout, "contract.txt", "other repository")
            git(checkout, "remote", "add", "origin", "https://example.test/other.git")

            assertThrows<ContractException> { gitRepo(remote, "main").load(workingDirectory) }
            assertThat(checkout.resolve("contract.txt").readText()).isEqualTo("owned by another repository")
        }

        @Test
        fun `managed directory without git metadata is left untouched`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)

            checkout.mkdirs()
            checkout.resolve("contract.txt").writeText("unowned contents")

            val failure = assertThrows<ContractException> { gitRepo(remote, "main").load(workingDirectory) }
            assertThat(failure.message).contains("must contain its own .git directory")
            assertThat(checkout.resolve("contract.txt").readText()).isEqualTo("unowned contents")
        }

        @Test
        fun `unreadable managed directory is not treated as empty`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)

            checkout.mkdirs()
            assumeTrue(checkout.setReadable(false, false), "Directory permissions could not be changed")
            try {
                assumeTrue(checkout.list() == null, "Directory listing remains available in this environment")
                val failure = assertThrows<ContractException> { gitRepo(remote, "main").load(workingDirectory) }
                assertThat(failure.message).contains("must contain its own .git directory")
                assertThat(checkout.exists()).isTrue()
            } finally {
                checkout.setReadable(true, false)
            }
        }

        @Test
        fun `repository names dot and dot dot are rejected as managed paths`(@TempDir tempDir: File) {
            val resolveManagedRepoDirectory = GitRepo::class.java
                .getDeclaredMethod("resolveManagedRepoDirectory", File::class.java)
                .apply { isAccessible = true }

            listOf(".", "..").forEach { repositoryName ->
                val repo = GitRepo("https://example.test/$repositoryName", null, emptyList(), emptyList(), "git")
                val failure = assertThrows<InvocationTargetException> {
                    resolveManagedRepoDirectory.invoke(repo, tempDir.resolve("repos"))
                }
                assertThat(failure.targetException).isInstanceOf(ContractException::class.java)
            }
        }

        @Test
        fun `managed checkout rejects git root outside checkout and preserves external contents`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)
            checkout.parentFile.mkdirs()
            git(tempDir, "clone", remote.url, checkout.absolutePath)

            val outside = tempDir.resolve("outside").apply { mkdirs() }
            val externalFile = outside.resolve("sentinel.txt").apply { writeText("preserve") }
            git(checkout, "config", "core.worktree", outside.absolutePath)

            val failure = assertThrows<ContractException> { gitRepo(remote, "main").load(workingDirectory) }

            assertThat(failure.message).contains("Git reports repository root")
            assertThat(externalFile.readText()).isEqualTo("preserve")
            assertThat(git(checkout, "config", "--local", "core.worktree").trim()).isEqualTo(outside.absolutePath)
        }

        @Test
        fun `managed checkout cannot follow a symlink outside its directory`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)
            checkout.parentFile.mkdirs()

            val outside = tempDir.resolve("outside").apply { mkdirs() }
            outside.resolve("sentinel.txt").writeText("preserve")
            try {
                Files.createSymbolicLink(checkout.toPath(), outside.toPath())
            } catch (_: Exception) {
                assumeTrue(false, "Symbolic links are unavailable in this environment")
            }

            assertThrows<ContractException> { gitRepo(remote, "main").load(workingDirectory) }
            assertThat(outside.resolve("sentinel.txt").readText()).isEqualTo("preserve")
        }

        @Test
        fun `managed checkout requires its own ordinary git metadata directory`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val checkout = managedCheckout(workingDirectory, remote.url)
            checkout.parentFile.mkdirs()

            val owner = tempDir.resolve("owner")
            git(tempDir, "clone", remote.url, owner.absolutePath)
            git(owner, "worktree", "add", "--detach", checkout.absolutePath, "origin/main")

            val failure = assertThrows<ContractException> { gitRepo(remote, "main").load(workingDirectory) }
            assertThat(failure.message).contains("must contain its own .git directory")
            assertThat(checkout.resolve("contract.txt").readText()).isEqualTo("main contract")
        }

        @Test
        fun `managed checkout with invalid git metadata cannot modify an enclosing repository`(@TempDir tempDir: File) {
            val remote = remoteRepository(tempDir)
            val workingDirectory = tempDir.resolve("consumer")
            val enclosingRepository = tempDir.resolve("enclosing").apply { mkdirs() }
            git(enclosingRepository, "init", "-b", "main")
            enclosingRepository.resolve("sentinel.txt").writeText("preserve")
            commit(enclosingRepository, "sentinel.txt", "initial enclosing state")

            val checkout = managedCheckout(workingDirectory, remote.url)
            checkout.mkdirs()
            checkout.resolve(".git").mkdirs()

            val headBefore = git(enclosingRepository, "rev-parse", "HEAD").trim()
            val branchBefore = git(enclosingRepository, "branch", "--show-current").trim()
            val statusBefore = git(enclosingRepository, "status", "--porcelain")

            assertThrows<NonZeroExitError> { gitRepo(remote, "main").load(workingDirectory) }
            assertThat(git(enclosingRepository, "rev-parse", "HEAD").trim()).isEqualTo(headBefore)
            assertThat(git(enclosingRepository, "branch", "--show-current").trim()).isEqualTo(branchBefore)
            assertThat(git(enclosingRepository, "status", "--porcelain")).isEqualTo(statusBefore)
            assertThat(enclosingRepository.resolve("sentinel.txt").readText()).isEqualTo("preserve")
        }

        @Test
        fun `bundled and home repositories retain precedence over managed checkout`(@TempDir tempDir: File) {
            val repoName = "precedence-${UUID.randomUUID()}"
            val bundle = File(Configuration.TEST_BUNDLE_RELATIVE_PATH).resolve(repoName)
            val home = tempDir.resolve("home")
            val previousHome = System.getProperty("user.home")
            val workingDirectory = tempDir.resolve("consumer")
            val repo = GitRepo(
                type = "git",
                branchName = null,
                stubContracts = emptyList(),
                gitRepositoryURL = "https://example.test/$repoName.git",
                testContracts = listOf(ContractSourceEntry("contract.txt")),
            )

            try {
                System.setProperty("user.home", home.absolutePath)

                val homeCheckout = home.resolve(".specmatic/repos/$repoName")
                homeCheckout.mkdirs()
                homeCheckout.resolve("contract.txt").writeText("home contract")

                bundle.mkdirs()
                bundle.resolve("contract.txt").writeText("bundled contract")
                assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("bundled contract")

                bundle.deleteRecursively()
                assertThat(repo.load(workingDirectory).single().readText()).isEqualTo("home contract")
            } finally {
                bundle.deleteRecursively()
                if (previousHome == null) System.clearProperty("user.home") else System.setProperty("user.home", previousHome)
            }
        }
    }

    private data class RemoteRepository(val directory: File, val seed: File, val url: String)
    private fun gitRepo(remote: RemoteRepository, branchName: String? = null) = GitRepo(
        type = "git",
        branchName = branchName,
        stubContracts = emptyList(),
        gitRepositoryURL = remote.url,
        testContracts = listOf(ContractSourceEntry("contract.txt")),
    )

    private fun GitRepo.load(workingDirectory: File): List<File> {
        return loadContracts(selector = { it.testContracts }, workingDirectory = workingDirectory.absolutePath, configFilePath = "")
            .map { File(it.path) }
    }

    private fun managedCheckout(workingDirectory: File, remoteUrl: String): File {
        val repositoryName = remoteUrl.substringAfterLast('/').substringAfterLast('\\').removeSuffix(".git")
        return workingDirectory.resolve("repos").resolve(repositoryName)
    }

    private fun fileUri(file: File): String {
        return file.toURI().toString().replaceFirst(Regex("^file:/+"), "file:///").removeSuffix("/")
    }

    private fun remoteRepository(root: File): RemoteRepository {
        val directory = root.resolve("contracts.git")
        val seed = root.resolve("seed")

        git(root, "init", "--bare", directory.absolutePath)
        git(root, "init", "-b", "main", seed.absolutePath)
        git(seed, "config", "user.name", "Specmatic Tests")
        git(seed, "config", "user.email", "specmatic-tests@example.com")

        seed.resolve("contract.txt").writeText("main contract")
        seed.resolve("support.txt").writeText("main support")
        seed.resolve(".gitignore").writeText("ignored.txt\n")

        git(seed, "add", ".")
        git(seed, "commit", "-m", "initial main")

        val url = fileUri(directory)
        git(seed, "remote", "add", "origin", url)
        git(seed, "push", "-u", "origin", "main")
        git(root, "--git-dir=${directory.absolutePath}", "symbolic-ref", "HEAD", "refs/heads/main")
        git(seed, "checkout", "-b", "feature")

        seed.resolve("contract.txt").writeText("feature contract")

        git(seed, "add", "contract.txt")
        git(seed, "commit", "-m", "feature contract")
        git(seed, "push", "-u", "origin", "feature")
        git(seed, "checkout", "main")

        return RemoteRepository(directory, seed, url)
    }

    private fun updateRemoteMain(remote: RemoteRepository, content: String) {
        git(remote.seed, "checkout", "main")
        remote.seed.resolve("contract.txt").writeText(content)
        git(remote.seed, "add", "contract.txt")
        git(remote.seed, "commit", "-m", content)
        git(remote.seed, "push", "origin", "main")
    }

    private fun commit(repository: File, @Suppress("SameParameterValue") fileName: String, message: String) {
        git(repository, "config", "user.name", "Specmatic Tests")
        git(repository, "config", "user.email", "specmatic-tests@example.com")
        git(repository, "add", fileName)
        git(repository, "commit", "-m", message)
    }

    private fun git(workingDirectory: File, vararg arguments: String): String {
        val processBuilder = ProcessBuilder(listOf("git") + arguments)
            .directory(workingDirectory)
            .redirectErrorStream(true)

        processBuilder.environment().remove("JAVA_TOOL_OPTIONS")
        val process = processBuilder.start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()

        check(exitCode == 0) { "git ${arguments.joinToString(" ")} failed with exit code $exitCode\n$output" }
        return output
    }

    private fun gitCommandFailing(
        tempDir: File,
        commandToFail: String,
        failClone: Boolean = false,
        symlinkToObserve: File? = null,
        observationMarker: File? = null
    ): String {
        assumeTrue(File("/bin/sh").exists(), "A POSIX shell is required for Git failure injection")
        val script = tempDir.resolve("git-wrapper.sh")
        val actualGit = Configuration.gitCommand

        val cloneFailure = if (failClone) $$"""
        if [ "$command_name" = "clone" ]; then
          echo "injected clone failure" >&2
          exit 79
        fi
        """.trimIndent() else ""

        val symlinkObservation = if (symlinkToObserve != null && observationMarker != null) $$"""
        if [ "$command_name" = "$$commandToFail" ] && [ -L '$${symlinkToObserve.absolutePath}' ]; then
          touch '$${observationMarker.absolutePath}'
        fi
        """.trimIndent() else ""

        script.writeText(
        $$"""#!/bin/sh
        command_name=""
        for argument in "$@"; do
          case "$argument" in
            clone|checkout|clean) command_name="$argument" ;;
          esac
        done
        $$symlinkObservation
        if [ "$command_name" = "$$commandToFail" ]; then
          echo "injected $$commandToFail failure" >&2
          exit 78
        fi
        $$cloneFailure
        exec '$${actualGit.replace("'", "'\\''")}' "$@"
        """.trimIndent())

        check(script.setExecutable(true)) { "Could not make Git wrapper executable" }
        return script.absolutePath
    }
}
