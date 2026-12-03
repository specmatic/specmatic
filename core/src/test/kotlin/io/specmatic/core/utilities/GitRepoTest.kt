package io.specmatic.core.utilities

import io.mockk.*
import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.git.GitCommand
import io.specmatic.core.git.checkout
import io.specmatic.core.git.clone
import io.specmatic.stub.captureStandardOutput
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class GitRepoTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun setup() {
            mockkStatic("io.specmatic.core.git.GitOperations")
            mockkStatic("io.specmatic.core.utilities.Utilities")
        }

        @JvmStatic
        @AfterAll
        fun teardown() {
            unmockkAll()
        }
    }

    @AfterEach
    fun clearMocks() {
        clearAllMocks()
    }

    @Test
    fun `should reset the directory and checkout the correct branch if directory on the wrong branch`(@TempDir tempDir: File) {
        tempDir.resolve("repos").resolve("specmatic").mkdirs()
        val fakeGit = mockk<GitCommand>()
        every { fakeGit.currentBranch() } returns "feature"

        every { getSystemGit(any()) } returns fakeGit
        every { clone(any(), any(), any()) } returns tempDir
        every { checkout(any(), any()) } returns Unit

        val gitRepo = GitRepo(
            gitRepositoryURL = "https://github.com/specmatic/specmatic.git",
            branchName = "main",
            testContracts = listOf(ContractSourceEntry("regular.yaml"), ContractSourceEntry("events.yaml", supportingInterface = true)),
            stubContracts = emptyList(),
            type = null
        )

        val contracts = gitRepo.loadContracts(workingDirectory = tempDir.canonicalPath, configFilePath = "", selector = { it.testContracts })
        assertThat(contracts.map { it.specificationPath to it.supportingInterface })
            .containsExactly("regular.yaml" to false, "events.yaml" to true)

        verify(exactly = 1) { clone(tempDir.canonicalFile.resolve("repos"), gitRepo, any()) }
        verify(exactly = 1) { checkout(tempDir,"main") }
    }

    @Test
    fun `should reset when branch does not match origin default while config branch is not set`(@TempDir tempDir: File) {
        tempDir.resolve("repos").resolve("specmatic").mkdirs()
        val fakeGit = mockk<GitCommand>()
        every { fakeGit.currentBranch() } returns "feature"
        every { fakeGit.getOriginDefaultBranchName() } returns "main"

        every { getSystemGit(any()) } returns fakeGit
        every { clone(any(), any(), any()) } returns tempDir
        every { checkout(any(), any()) } returns Unit

        val gitRepo = GitRepo(
            gitRepositoryURL = "https://github.com/specmatic/specmatic.git",
            branchName = null,
            testContracts = emptyList(),
            stubContracts = emptyList(),
            type = null
        )
        gitRepo.loadContracts(workingDirectory = tempDir.canonicalPath, configFilePath = "", selector = { it.stubContracts })

        verify(exactly = 1) { clone(tempDir.canonicalFile.resolve("repos"), gitRepo, any()) }
        verify(exactly = 0) { checkout(tempDir,"main") }
    }

    @Test
    fun `should not re-clone when current branch matches origin default while config branch is not set`(@TempDir tempDir: File) {
        tempDir.resolve("repos").resolve("specmatic").mkdirs()
        val fakeGit = mockk<GitCommand>()
        every { fakeGit.currentBranch() } returns "main"
        every { fakeGit.getOriginDefaultBranchName() } returns "main"
        every { fakeGit.fetch() } returns ""
        every { fakeGit.revisionsBehindCount() } returns 0
        every { fakeGit.statusPorcelain() } returns ""
        every { fakeGit.currentRemoteBranch() } returns "origin/main"

        every { getSystemGit(any()) } returns fakeGit
        every { getSystemGitWithAuth(any(), any(), "https://github.com/specmatic/specmatic.git") } returns fakeGit
        every { clone(any(), any(), any()) } returns tempDir
        every { checkout(any(), any()) } returns Unit

        val gitRepo = GitRepo(
            gitRepositoryURL = "https://github.com/specmatic/specmatic.git",
            branchName = null,
            testContracts = emptyList(),
            stubContracts = emptyList(),
            type = null
        )
        val (stdOut, _) = captureStandardOutput {
            gitRepo.loadContracts(workingDirectory = tempDir.canonicalPath, configFilePath = "", selector = { it.stubContracts })
        }

        verify(exactly = 0) { clone(tempDir.resolve("repos"), gitRepo, any()) }
        verify(exactly = 0) { checkout(tempDir,"main") }
        assertThat(stdOut).containsIgnoringWhitespaces("Contract repo exists, is clean, and is up to date with remote.")
    }

    @Test
    fun `should treat repo as up to date when upstream is missing`(@TempDir tempDir: File) {
        tempDir.resolve("repos").resolve("specmatic").mkdirs()
        val fakeGit = mockk<GitCommand>()
        every { fakeGit.currentBranch() } returns "feature/match-branch"
        every { fakeGit.getOriginDefaultBranchName() } returns "feature/match-branch"
        every { fakeGit.currentRemoteBranch() } returns "feature/match-branch"
        every { fakeGit.statusPorcelain() } returns ""

        every { getSystemGit(any()) } returns fakeGit
        every { getSystemGitWithAuth(any(), any(), "https://github.com/specmatic/specmatic.git") } returns fakeGit
        every { clone(any(), any(), any()) } returns tempDir
        every { checkout(any(), any()) } returns Unit

        val gitRepo = GitRepo(
            gitRepositoryURL = "https://github.com/specmatic/specmatic.git",
            branchName = null,
            testContracts = emptyList(),
            stubContracts = emptyList(),
            type = null
        )

        gitRepo.loadContracts(workingDirectory = tempDir.canonicalPath, configFilePath = "", selector = { it.stubContracts })

        verify(exactly = 0) { fakeGit.fetch() }
        verify(exactly = 0) { fakeGit.revisionsBehindCount() }
    }

    @Test
    fun `should skip fetch when the checkout was fetched within the cache time`(@TempDir tempDir: File) {
        val repoDir = existingCheckout(tempDir)
        repoDir.resolve(".git/specmatic-last-fetch").writeText("")
        val fakeGit = upToDateGit()

        loadWithFetchCacheSeconds(tempDir, fakeGit, 60)

        verify(exactly = 0) { fakeGit.fetch() }
        verify(exactly = 1) { fakeGit.revisionsBehindCount() }
    }

    @Test
    fun `should fetch and refresh the marker when the last fetch is older than the cache time`(@TempDir tempDir: File) {
        val repoDir = existingCheckout(tempDir)
        val marker = repoDir.resolve(".git/specmatic-last-fetch").apply { writeText("") }
        val oldTime = System.currentTimeMillis() - 120_000
        marker.setLastModified(oldTime)
        val fakeGit = upToDateGit()

        loadWithFetchCacheSeconds(tempDir, fakeGit, 60)

        verify(exactly = 1) { fakeGit.fetch() }
        assertThat(marker.lastModified()).isGreaterThan(oldTime)
    }

    @Test
    fun `should fetch when the marker is dated in the future`(@TempDir tempDir: File) {
        val repoDir = existingCheckout(tempDir)
        val marker = repoDir.resolve(".git/specmatic-last-fetch").apply { writeText("") }
        marker.setLastModified(System.currentTimeMillis() + 3_600_000)
        val fakeGit = upToDateGit()

        loadWithFetchCacheSeconds(tempDir, fakeGit, 60)

        verify(exactly = 1) { fakeGit.fetch() }
    }

    @Test
    fun `should still load contracts when the marker cannot be written`(@TempDir tempDir: File) {
        val repoDir = existingCheckout(tempDir)
        // A folder where the marker file should be makes writing the marker fail.
        repoDir.resolve(".git/specmatic-last-fetch").apply { mkdirs() }.setLastModified(System.currentTimeMillis() - 120_000)
        val fakeGit = upToDateGit()

        loadWithFetchCacheSeconds(tempDir, fakeGit, 60)

        verify(exactly = 1) { fakeGit.fetch() }
    }

    @Test
    fun `should always fetch and write no marker when the cache is off`(@TempDir tempDir: File) {
        val repoDir = existingCheckout(tempDir)
        val fakeGit = upToDateGit()

        loadWithFetchCacheSeconds(tempDir, fakeGit, 0)

        verify(exactly = 1) { fakeGit.fetch() }
        assertThat(repoDir.resolve(".git/specmatic-last-fetch")).doesNotExist()
    }

    @Test
    fun `should write the marker after a fresh clone when the cache is on`(@TempDir tempDir: File) {
        val clonedDir = tempDir.resolve("cloned").apply { resolve(".git").mkdirs() }
        every { clone(any(), any(), any()) } returns clonedDir
        every { checkout(any(), any(), any()) } returns Unit

        loadWithFetchCacheSeconds(tempDir, mockk(), 60)

        assertThat(clonedDir.resolve(".git/specmatic-last-fetch")).exists()
    }

    private fun existingCheckout(tempDir: File): File =
        tempDir.resolve("repos").resolve("specmatic").apply { resolve(".git").mkdirs() }

    private fun upToDateGit(): GitCommand {
        val fakeGit = mockk<GitCommand>()
        every { fakeGit.currentBranch() } returns "main"
        every { fakeGit.currentRemoteBranch() } returns "origin/main"
        every { fakeGit.fetch() } returns ""
        every { fakeGit.revisionsBehindCount() } returns 0
        every { fakeGit.statusPorcelain() } returns ""
        return fakeGit
    }

    private fun loadWithFetchCacheSeconds(tempDir: File, fakeGit: GitCommand, cacheSeconds: Long) {
        val specmaticConfig = mockk<SpecmaticConfig>()
        every { specmaticConfig.getGitFetchCacheSeconds() } returns cacheSeconds
        every { getSystemGit(any()) } returns fakeGit
        every { getSystemGitWithAuth(any(), any(), any()) } returns fakeGit

        val gitRepo = GitRepo(
            gitRepositoryURL = "https://github.com/specmatic/specmatic.git",
            branchName = "main",
            testContracts = emptyList(),
            stubContracts = emptyList(),
            type = null,
            specmaticConfig = specmaticConfig
        )
        gitRepo.loadContracts(workingDirectory = tempDir.canonicalPath, configFilePath = "", selector = { it.stubContracts })
    }
}
