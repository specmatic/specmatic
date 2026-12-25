package io.specmatic.core.git

import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.specmatic.core.Auth
import io.specmatic.core.Configuration
import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.SpecmaticConfigV1V2Common
import io.specmatic.core.azure.AzureAuthCredentials
import io.specmatic.core.azure.NoGitAuthCredentials
import io.specmatic.core.pattern.ContractException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class GitOperationsTest {
    @AfterEach
    fun tearDown() {
        clearAllMocks()
    }

    @Test
    fun `clone should use system git when it succeeds`() {
        val gitRepositoryURI = "https://github.com/specmatic/enterprise.git"
        val cloneDirectory = File("enterprise")
        val systemGit = mockk<GitCommand>()

        every { systemGit.shallowClone(gitRepositoryURI, cloneDirectory, null) } returns mockk<SystemGit>()

        cloneWithSystemGit(gitRepositoryURI, cloneDirectory, null, systemGit)

        verify(exactly = 1) { systemGit.shallowClone(gitRepositoryURI, cloneDirectory, null) }
    }

    @Test
    fun `clone should fail clearly when the configured system git is unavailable`(@TempDir tempDir: File) {
        val gitRepositoryURI = "https://github.com/specmatic/enterprise.git"
        val cloneDirectory = tempDir.resolve("enterprise")
        val originalGitCommand = Configuration.gitCommand
        Configuration.gitCommand = tempDir.resolve("missing-git").absolutePath

        try {
            val exception = assertThrows<ContractException> {
                cloneWithSystemGit(
                    gitRepositoryURI,
                    cloneDirectory,
                    null,
                    SystemGit(tempDir.absolutePath, authCredentials = NoGitAuthCredentials)
                )
            }

            assertThat(exception.message).contains("Error running")
            assertThat(exception.message).contains("missing-git")
        } finally {
            Configuration.gitCommand = originalGitCommand
        }
    }

    @Test
    fun `clone should wrap a real nonzero git clone exit`(@TempDir tempDir: File) {
        val gitRepositoryURI = tempDir.resolve("missing-repository").absolutePath
        val cloneDirectory = tempDir.resolve("enterprise")

        val exception = assertThrows<ContractException> {
            cloneWithSystemGit(
                gitRepositoryURI,
                cloneDirectory,
                null,
                SystemGit(tempDir.absolutePath, authCredentials = NoGitAuthCredentials)
            )
        }

        assertThat(exception.message).contains("Error executing")
        assertThat(exception.message).contains(gitRepositoryURI)
    }

    @Test
    fun `clone should enrich auth related system git failures`() {
        val gitRepositoryURI = "https://github.com/specmatic/enterprise.git"
        val cloneDirectory = File("enterprise")
        val systemGit = mockk<GitCommand>()
        val originalMessage =
            """
            remote: Write access to repository not granted.
            fatal: unable to access '$gitRepositoryURI/': The requested URL returned error: 403
            """.trimIndent()

        every { systemGit.shallowClone(gitRepositoryURI, cloneDirectory, null) } throws NonZeroExitError(originalMessage, 128)

        val exception = assertThrows<ContractException> {
            cloneWithSystemGit(gitRepositoryURI, cloneDirectory, null, systemGit)
        }

        assertThat(exception.message).contains("Failed to read contract repository $gitRepositoryURI")
        assertThat(exception.message).contains("Specmatic only needs read access to load contracts.")
        assertThat(exception.message).contains("Write access to repository not granted")
        assertThat(exception.message).contains("The requested URL returned error: 403")
    }

    @Test
    fun `clone should preserve non auth system git failure messages`() {
        val gitRepositoryURI = "https://github.com/specmatic/enterprise.git"
        val cloneDirectory = File("enterprise")
        val systemGit = mockk<GitCommand>()

        every { systemGit.shallowClone(gitRepositoryURI, cloneDirectory, null) } throws NonZeroExitError("repository unavailable", 128)

        val exception = assertThrows<ContractException> {
            cloneWithSystemGit(gitRepositoryURI, cloneDirectory, null, systemGit)
        }

        assertThat(exception.message).isEqualTo("repository unavailable")
        assertThat(exception.message).doesNotContain("Specmatic only needs read access")
    }

    @Test
    fun `clone should use cause message when system git throwable message is null`() {
        val gitRepositoryURI = "https://github.com/specmatic/enterprise.git"
        val cloneDirectory = File("enterprise")
        val systemGit = mockk<GitCommand>()

        every { systemGit.shallowClone(gitRepositoryURI, cloneDirectory, null) } throws RuntimeException(null, IllegalStateException("deep cause"))

        val exception = assertThrows<ContractException> {
            cloneWithSystemGit(gitRepositoryURI, cloneDirectory, null, systemGit)
        }

        assertThat(exception.message).isEqualTo("deep cause")
    }

    @Test
    fun shouldNotChangeGitRepoUrlWhenThereAreNoEnvVariables() {
        val gitRepositoryURI = "https://gitlab.com/group/project.git"
        val evaluatedGitRepositoryURI =
            evaluateEnvVariablesInGitRepoURI(gitRepositoryURI = gitRepositoryURI, emptyMap())
        assertThat(evaluatedGitRepositoryURI).isEqualTo(gitRepositoryURI)
    }

    @Test
    fun shouldChangeGitRepoUrlWhenThereIsOneEnvVariable() {
        val gitRepositoryURI = "https://gitlab-ci-token:${'$'}{CI_JOB_TOKEN}@gitlab.com/group/project.git"
        val evaluatedGitRepositoryURI =
            evaluateEnvVariablesInGitRepoURI(gitRepositoryURI = gitRepositoryURI, mapOf("CI_JOB_TOKEN" to "token"))
        assertThat(evaluatedGitRepositoryURI).isEqualTo("https://gitlab-ci-token:token@gitlab.com/group/project.git")
    }

    @Test
    fun shouldChangeGitRepoUrlWhenThereAreMultipleEnvVariable() {
        val gitRepositoryURI = "https://${'$'}{USER_NAME}:${'$'}{PASSWORD}@gitlab.com/group/project.git"
        val evaluatedGitRepositoryURI =
            evaluateEnvVariablesInGitRepoURI(
                gitRepositoryURI = gitRepositoryURI,
                mapOf("USER_NAME" to "john", "PASSWORD" to "password")
            )
        assertThat(evaluatedGitRepositoryURI).isEqualTo("https://john:password@gitlab.com/group/project.git")
    }

    @Test
    fun shouldNotEvaluatePatternsThatResembleEnvVarsWhenTheValueIsNotAvailable() {
        val gitRepositoryURI = "https://gitlab-ci-token:${'$'}{CI_JOB_TOKEN}@gitlab.com/group/${'$'}{do-not-eval}/project.git"
        val evaluatedGitRepositoryURI =
            evaluateEnvVariablesInGitRepoURI(
                gitRepositoryURI = gitRepositoryURI,
                mapOf("CI_JOB_TOKEN" to "token")
            )
        assertThat(evaluatedGitRepositoryURI).isEqualTo("https://gitlab-ci-token:token@gitlab.com/group/${'$'}{do-not-eval}/project.git")
    }

    @Test
    fun shouldReturnPersonalAccessTokenFromAuthConfig() {
        val specmaticConfig = SpecmaticConfigV1V2Common(auth = Auth(personalAccessToken = "token-123"))

        assertThat(getPersonalAccessToken(specmaticConfig, "https://gihub.com/org/repo.git")).isEqualTo("token-123")
    }

    @Test
    fun shouldReturnNullWhenPersonalAccessTokenIsNotConfigured() {
        val specmaticConfig = SpecmaticConfig()

        assertThat(getPersonalAccessToken(specmaticConfig, "https://gihub.com/org/repo.git")).isNull()
    }

    @Test
    fun `system git auth headers should support personal access tokens`() {
        val credentials = AzureAuthCredentials(
            SpecmaticConfigV1V2Common(auth = Auth(personalAccessToken = "token-123")),
            "https://github.com/specmatic/enterprise.git"
        )

        assertThat(credentials.gitCommandAuthHeaders()).containsExactly(
            "-c",
            "http.extraHeader=Authorization: Basic dG9rZW4tMTIzOg=="
        )
    }

    @Test
    fun `system git auth headers should support bearer files`(@TempDir tempDir: File) {
        val bearerFile = tempDir.resolve("bearer.txt").apply { writeText("bearer-token\n") }
        val credentials = AzureAuthCredentials(
            SpecmaticConfigV1V2Common(auth = Auth(bearerFile = bearerFile.absolutePath)),
            "https://github.com/specmatic/enterprise.git"
        )

        assertThat(credentials.gitCommandAuthHeaders()).containsExactly(
            "-c",
            "http.extraHeader=Authorization: Bearer bearer-token"
        )
    }

    @Test
    fun shouldReturnPersonalAccessTokenFromHomeDirectoryConfig(@TempDir tempDir: Path) {
        val originalHome = System.getProperty("user.home")
        val originalPersonalAccessTokenProperty = System.getProperty("personalAccessToken")

        System.setProperty("user.home", tempDir.toString())
        System.clearProperty("personalAccessToken")

        val configFile = tempDir.resolve("specmatic-azure.json").toFile()
        configFile.writeText("""{"azure-access-token":"token-456"}""")

        try {
            val specmaticConfig = SpecmaticConfig()

            assertThat(getPersonalAccessToken(specmaticConfig, "https://gihub.com/org/repo.git")).isEqualTo("token-456")
        } finally {
            System.setProperty("user.home", originalHome)
            if (originalPersonalAccessTokenProperty == null) {
                System.clearProperty("personalAccessToken")
            } else {
                System.setProperty("personalAccessToken", originalPersonalAccessTokenProperty)
            }
        }
    }
}
