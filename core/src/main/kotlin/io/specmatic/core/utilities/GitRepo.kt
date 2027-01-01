package io.specmatic.core.utilities

import io.specmatic.core.APPLICATION_NAME_LOWER_CASE
import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.Configuration
import io.specmatic.core.git.GitCommand
import io.specmatic.core.git.NonZeroExitError
import io.specmatic.core.git.SystemGit
import io.specmatic.core.git.clone
import io.specmatic.core.git.evaluateEnvVariablesInGitRepoURI
import io.specmatic.core.log.logger
import io.specmatic.core.pattern.ContractException
import java.io.File
import java.io.IOException
import java.nio.file.Files

interface GitSource

data class GitRepo(
    val gitRepositoryURL: String,
    val branchName: String?,
    override val testContracts: List<ContractSourceEntry>,
    override val stubContracts: List<ContractSourceEntry>,
    override val type: String?,
    val useCurrentBranchForCentralRepo: Boolean = false,
    private val specmaticConfig: SpecmaticConfig = SpecmaticConfig()
) : ContractSource, GitSource {
    private val repoName = gitRepositoryURL.substringAfterLast('/').substringAfterLast('\\').removeSuffix(".git")
    override fun pathDescriptor(path: String): String {
        return "${repoName}:${path}"
    }

    override fun directoryRelativeTo(workingDirectory: File) =
        workingDirectory.resolve(repoName)

    override fun getLatest(sourceGit: SystemGit) {
        sourceGit.pull()
    }

    override fun pushUpdates(sourceGit: SystemGit) {
        commitAndPush(sourceGit)
    }

    override fun loadContracts(
        selector: ContractsSelectorPredicate,
        workingDirectory: String,
        configFilePath: String
    ): List<ContractPathData> {
        val userHome = File(System.getProperty("user.home"))
        val defaultSpecmaticWorkingDir = userHome.resolve(".$APPLICATION_NAME_LOWER_CASE/repos")
        val defaultRepoDir = directoryRelativeTo(defaultSpecmaticWorkingDir)

        val bundleDir = File(Configuration.TEST_BUNDLE_RELATIVE_PATH).resolve(repoName)

        val repoDir = when {
            bundleDir.exists() -> {
                logger.log("Using contracts from ${bundleDir.path}")
                bundleDir
            }

            defaultRepoDir.exists() -> {
                logger.log("Using contracts in home dir")
                defaultRepoDir
            }

            else -> loadManagedRepository(workingDirectory)
        }

        return selector.select(this).map {
            ContractPathData(
                baseDir = repoDir.path,
                path = repoDir.resolve(it.path).path,
                provider = type,
                repository = gitRepositoryURL,
                branch = branchName,
                specificationPath = it.path,
                baseUrl = it.baseUrl,
                generative = it.generative,
                exampleDirPaths = it.exampleDirPaths,
                supportingInterface = it.supportingInterface,
            )
        }
    }

    override fun stubDirectoryToContractPath(contractPathDataList: List<ContractPathData>): List<Pair<String, String>> {
        return stubContracts.mapNotNull { contractSourceEntry ->
            val directory = contractPathDataList.firstOrNull {
                it.specificationPath.orEmpty() == contractSourceEntry.path
            }?.baseDir ?: return@mapNotNull null

            directory to contractSourceEntry.path
        }
    }

    private fun localRepoDir(workingDirectory: String): File {
        return File(workingDirectory).resolve("repos")
    }

    private fun loadManagedRepository(workingDirectory: String): File {
        val reposBaseDir = localRepoDir(workingDirectory)
        val repositoryDirectory = resolveManagedRepoDirectory(reposBaseDir)
        return ManagedRepositoryLock.withLock(repositoryDirectory) {
            prepareManagedRepository(repositoryDirectory)
        }
    }

    private fun prepareManagedRepository(repositoryDirectory: File): File {
        logger.log("Looking for a contract repo checkout at: ${repositoryDirectory.canonicalPath}")
        when {
            !repositoryDirectory.exists() -> {
                logger.log("Contract repository does not exist.")
            }
            repositoryDirectory.list()?.isEmpty() == true -> {
                logger.log("Contract repository directory is empty.")
            }
            else -> {
                return synchronizeManagedRepository(repositoryDirectory)
            }
        }

        return cloneManagedRepository(repositoryDirectory.parentFile)
    }

    private fun resolveManagedRepoDirectory(reposBaseDir: File): File {
        val repositoryDirectory = directoryRelativeTo(reposBaseDir)
        val isDirectChild = repositoryDirectory.canonicalFile.parentFile == reposBaseDir.canonicalFile
        val isSymbolicLink = Files.isSymbolicLink(reposBaseDir.toPath()) || Files.isSymbolicLink(repositoryDirectory.toPath())

        if (!isDirectChild || isSymbolicLink) {
            throw ContractException("Contract repository path must be a direct, non-symlink child of ${reposBaseDir.absolutePath}")
        }

        return repositoryDirectory
    }

    private fun synchronizeManagedRepository(repositoryDirectory: File): File {
        val sourceGit = getSystemGitWithAuth(repositoryDirectory.path, specmaticConfig, gitRepositoryURL)
        verifyManagedRepository(repositoryDirectory, sourceGit)

        val selectedBranch = branchName ?: sourceGit.getOriginDefaultBranchName()
        if (selectedBranch == null) {
            logger.log("Local origin/HEAD is unavailable. Re-cloning to obtain the remote default branch.")
            return recloneManagedRepository(repositoryDirectory)
        }

        val branchSelection = branchName?.let { "branch '$it'" } ?: "remote default branch '$selectedBranch'"
        logger.log("Synchronizing contract repository at ${repositoryDirectory.absolutePath} using $branchSelection.")
        sourceGit.fetchRemoteBranch(selectedBranch)

        try {
            sourceGit.checkoutAndCleanRemoteBranch(selectedBranch)
        } catch (failure: NonZeroExitError) {
            logger.log("Local checkout or cleanup failed: $failure. Attempting re-clone.")
            return recloneManagedRepository(repositoryDirectory, failure)
        }

        logger.log("Successfully synchronized contract repository at ${repositoryDirectory.absolutePath} using $branchSelection.")
        return repositoryDirectory
    }

    private fun recloneManagedRepository(repositoryDirectory: File, originalFailure: Throwable? = null): File {
        logger.log("Re-cloning contract repository at ${repositoryDirectory.absolutePath}.")

        return try {
            deleteManagedRepository(repositoryDirectory)
            cloneManagedRepository(repositoryDirectory.parentFile).also {
                logger.log("Contract repository re-clone succeeded at ${it.absolutePath}.")
            }
        } catch (failure: Exception) {
            val message = "Could not re-clone contract repository at ${repositoryDirectory.absolutePath}"
            val originalFailureDetail = originalFailure?.let { " Original failure: $it." }.orEmpty()
            val exception = ContractException(
                exceptionCause = failure,
                errorMessage = "$message. Recovery failure: $failure.$originalFailureDetail"
            )

            originalFailure?.let(exception::addSuppressed)
            throw exception
        }
    }

    private fun deleteManagedRepository(repositoryDirectory: File) {
        Files.walk(repositoryDirectory.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { path ->
                if (!path.toFile().delete()) {
                    throw IOException("Could not delete $path")
                }
            }
        }
    }

    private fun cloneManagedRepository(reposBaseDir: File): File {
        reposBaseDir.mkdirs()
        val branchSelection = branchName?.let { "branch '$it'" } ?: "the remote default branch"
        logger.log("Cloning contract repository using $branchSelection.")
        return clone(reposBaseDir, this, specmaticConfig)
    }

    private fun verifyManagedRepository(repositoryDirectory: File, sourceGit: GitCommand) {
        val expectedRoot = repositoryDirectory.canonicalFile

        val gitDirectory = repositoryDirectory.resolve(".git").toPath()
        if (Files.isSymbolicLink(gitDirectory) || !Files.isDirectory(gitDirectory)) {
            throw ContractException(errorMessage = """
            Cannot establish ownership of contract repository at ${repositoryDirectory.absolutePath}.
            It must contain its own .git directory as an ordinary directory.
            """.trimIndent())
        }

        val actualRoot = File(sourceGit.gitRoot()).canonicalFile
        if (actualRoot != expectedRoot) {
            throw ContractException(errorMessage = """
            Cannot establish ownership of contract repository at ${repositoryDirectory.absolutePath}.
            Git reports repository root ${actualRoot.absolutePath}.
            """.trimIndent())
        }

        val expectedRemote = evaluateEnvVariablesInGitRepoURI(gitRepositoryURL, System.getenv())
        if (!sourceGit.remoteUrlMatches(expectedRemote, repositoryDirectory.parentFile)) {
            throw ContractException(errorMessage = """
            Cannot establish ownership of contract repository at ${repositoryDirectory.absolutePath}.
            Its origin fetch URL does not match its configured remote.
            """.trimIndent())
        }
    }
}
