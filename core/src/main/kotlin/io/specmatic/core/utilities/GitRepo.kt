package io.specmatic.core.utilities

import io.specmatic.core.APPLICATION_NAME_LOWER_CASE
import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.Configuration
import io.specmatic.core.git.SystemGit
import io.specmatic.core.git.checkout
import io.specmatic.core.git.clone
import io.specmatic.core.log.logger
import java.io.File

interface GitSource

private const val FETCH_MARKER_FILE_NAME = "specmatic-last-fetch"

data class GitRepo(
    val gitRepositoryURL: String,
    val branchName: String?,
    override val testContracts: List<ContractSourceEntry>,
    override val stubContracts: List<ContractSourceEntry>,
    override val type: String?,
    val useCurrentBranchForCentralRepo: Boolean = false,
    private val specmaticConfig: SpecmaticConfig = SpecmaticConfig()
) : ContractSource, GitSource {
    private val repoName = gitRepositoryURL.split("/").last().removeSuffix(".git")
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

            else -> {
                val reposBaseDir = localRepoDir(workingDirectory)
                val contractsRepoDir =  this.directoryRelativeTo(reposBaseDir)
                logger.log("Looking for a contract repo checkout at: ${contractsRepoDir.canonicalPath}")
                when {
                    !contractsRepoDir.exists() -> {
                        logger.log("Contract repo dir does not exist.")
                        cloneRepoAndCheckoutBranch(reposBaseDir, this)
                    }
                    isNotOnBranch(contractsRepoDir) -> {
                        logger.log("Contract repo exists but is not on the correct branch.")
                        cloneRepoAndCheckoutBranch(reposBaseDir, this)
                    }
                    isBehind(contractsRepoDir) -> {
                        logger.log("Contract repo exists but is behind the remote.")
                        cloneRepoAndCheckoutBranch(reposBaseDir, this)
                    }
                    isClean(contractsRepoDir) -> {
                        logger.log("Contract repo exists, is clean, and is up to date with remote.")
                        contractsRepoDir
                    }
                    else -> {
                        logger.log("Contract repo exists, but it is not clean.")
                        cloneRepoAndCheckoutBranch(reposBaseDir, this)
                    }
                }
            }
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

    private fun isNotOnBranch(contractRepoDir: File): Boolean {
        val sourceGit = getSystemGit(contractRepoDir.path)
        val expectedBranch = branchName ?: sourceGit.getOriginDefaultBranchName()
        val currentBranch = sourceGit.currentBranch()
        return expectedBranch != currentBranch
    }

    private fun isClean(contractsRepoDir: File): Boolean {
        val sourceGit = getSystemGit(contractsRepoDir.path)
        return sourceGit.statusPorcelain().isEmpty()
    }

    private fun isBehind(contractsRepoDir: File): Boolean {
        val sourceGit = getSystemGitWithAuth(contractsRepoDir.path, specmaticConfig, gitRepositoryURL)
        val currentBranch = sourceGit.currentBranch()
        val upstreamBranch = sourceGit.currentRemoteBranch()

        if (upstreamBranch == currentBranch) {
            logger.debug("No upstream found for branch $currentBranch in ${contractsRepoDir.path}. Assuming repository is up to date.")
            return false
        }

        if (wasFetchedRecently(contractsRepoDir)) {
            logger.log("Skipping git fetch, ${contractsRepoDir.path} was fetched in the last ${specmaticConfig.getGitFetchCacheSeconds()} seconds.")
        } else {
            sourceGit.fetch()
            recordFetch(contractsRepoDir)
        }

        // Without a fresh fetch, this compares against the remote branch as of the last fetch.
        return sourceGit.revisionsBehindCount() > 0
    }

    // The marker file's last-modified time records when this checkout last got the remote's latest commits.
    private fun fetchMarkerFile(repoDir: File): File = repoDir.resolve(".git").resolve(FETCH_MARKER_FILE_NAME)

    private fun wasFetchedRecently(repoDir: File): Boolean {
        val cacheMillis = specmaticConfig.getGitFetchCacheSeconds() * 1000
        if (cacheMillis <= 0) return false

        val marker = fetchMarkerFile(repoDir)
        if (!marker.exists()) return false

        // A marker dated in the future (for example, after a clock change) is not trusted, so the repo is fetched.
        val ageMillis = System.currentTimeMillis() - marker.lastModified()
        return ageMillis in 0 until cacheMillis
    }

    private fun recordFetch(repoDir: File) {
        if (specmaticConfig.getGitFetchCacheSeconds() <= 0) return

        // .git is a file, not a folder, in git worktrees and submodules; skip the marker there.
        if (!repoDir.resolve(".git").isDirectory) return

        // The marker only saves time later, so failing to write it must not fail loading the contracts.
        try {
            fetchMarkerFile(repoDir).writeText(System.currentTimeMillis().toString())
        } catch (e: Exception) {
            logger.log("Could not record the git fetch time for ${repoDir.path}, so the next load will fetch again: ${e.message}")
        }
    }

    private fun cloneRepoAndCheckoutBranch(reposBaseDir: File, gitRepo: GitRepo): File {
        logger.log("Cloning $gitRepositoryURL into ${reposBaseDir.path}")
        reposBaseDir.mkdirs()
        val repositoryDirectory = clone(reposBaseDir, gitRepo, specmaticConfig)
        when (branchName) {
            null -> logger.log("No branch specified, using default branch")
            else -> checkout(repositoryDirectory, branchName, useCurrentBranchForCentralRepo)
        }

        // A fresh clone is as current as a fetch, so loads within the cache window can skip fetching, in this run or later ones.
        recordFetch(repositoryDirectory)
        return repositoryDirectory
    }

    private fun localRepoDir(workingDirectory: String): File = File(workingDirectory).resolve("repos")
}
