package io.specmatic.core.git

import io.specmatic.core.Configuration
import io.specmatic.core.azure.AuthCredentials
import io.specmatic.core.azure.NoGitAuthCredentials
import io.specmatic.core.log.logger
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.utilities.ExternalCommand
import io.specmatic.core.utilities.exceptionCauseMessage
import java.io.File
import java.nio.file.Paths
import kotlin.io.path.absolutePathString

class SystemGit(override val workingDirectory: String = ".", private val prefix: String = "- ", val authCredentials: AuthCredentials = NoGitAuthCredentials) : GitCommand {
    private fun executeWithAuth(vararg command: String): String {
        val gitExecutable = listOf(Configuration.gitCommand)
        val auth = authCredentials.gitCommandAuthHeaders()

        return execute(gitExecutable + auth + command.toList())
    }

    private fun execute(command: List<String>): String =
        executeCommandWithWorkingDirectory(prefix, workingDirectory, command.toList().toTypedArray())

    private fun execute(vararg command: String): String =
        executeCommandWithWorkingDirectory(prefix, workingDirectory, command.toList().toTypedArray())

    private fun executeCommandWithWorkingDirectory(
        prefix: String,
        workingDirectory: String,
        command: Array<String>
    ): String {
        logger.debug("${prefix}Executing: ${command.joinToString(" ")}")
        return ExternalCommand(
            command,
            workingDirectory,
            mapOf("GIT_SSL_NO_VERIFY" to "true")
        ).executeAsSeparateProcess()
    }

    fun init(): SystemGit = this.also { execute(Configuration.gitCommand, "init") }
    override fun add(): SystemGit = this.also { execute(Configuration.gitCommand, "add", ".") }
    override fun add(relativePath: String): SystemGit = this.also { execute(Configuration.gitCommand, "add", relativePath) }
    override fun commit(): SystemGit = this.also { execute(Configuration.gitCommand, "commit", "-m", "Updated contract") }
    override fun push(): SystemGit = this.also { executeWithAuth(Configuration.gitCommand, "push") }
    override fun pull(): SystemGit = this.also { executeWithAuth(Configuration.gitCommand, "pull") }
    override fun resetHard(): SystemGit = this.also { execute(Configuration.gitCommand, "reset", "--hard", "HEAD") }
    override fun resetMixed(): SystemGit = this.also { execute(Configuration.gitCommand, "reset", "--mixed", "HEAD") }
    override fun mergeAbort(): SystemGit = this.also { execute(Configuration.gitCommand, "merge", "--aborg") }
    override fun checkout(branchName: String): SystemGit = this.also { execute(Configuration.gitCommand, "checkout", branchName) }
    override fun checkoutWithCreate(branchName: String): SystemGit = this.also { execute(Configuration.gitCommand, "checkout", "-B", branchName) }
    override fun merge(branchName: String): SystemGit = this.also { execute(Configuration.gitCommand, "merge", branchName) }
    override fun clone(gitRepositoryURI: String, cloneDirectory: File): SystemGit =
        this.also { executeWithAuth("clone", evaluateEnvVariablesInGitRepoURI(gitRepositoryURI, System.getenv()), cloneDirectory.absolutePath) }
    override fun exists(treeish: String, relativePath: String): Boolean {
        return try {
            show(treeish, relativePath)
            true
        } catch(e: NonZeroExitError) {
            false
        }
    }

    override fun stash(): Boolean {
        val stashListSizeBefore = getStashListSize()
        execute(Configuration.gitCommand, "stash", "push", "-m", "tmp")
        return getStashListSize() > stashListSizeBefore
    }

    override fun stashPop(): SystemGit = this.also { execute(Configuration.gitCommand, "stash", "pop") }

    override fun getCurrentBranch(): String {
        return execute(Configuration.gitCommand, "git", "diff", "--name-only", "master")
    }

    override fun statusPorcelain(): String {
        return execute(Configuration.gitCommand, "status", "--porcelain")
    }

    override fun fetch(): String {
        return executeWithAuth("fetch")
    }

    override fun revisionsBehindCount(): Int {
        return execute(Configuration.gitCommand, "rev-list", "--count", "HEAD..@{u}").trim().toInt()
    }

    override fun checkIgnore(path: String): String {
        return try {
            execute(Configuration.gitCommand, "check-ignore", path)
        } catch (nonZeroExitError:NonZeroExitError) {
            ""
        }
    }

    override fun getFilesChangedInCurrentBranch(baseBranch: String): List<String> {
        val committedLocalChanges =
            execute(Configuration.gitCommand, "diff", baseBranch, "HEAD", "--name-status").trim().lines()
        val uncommittedChanges =
            execute(Configuration.gitCommand, "diff", "HEAD", "--name-status").trim().lines()

        return (committedLocalChanges + uncommittedChanges).map {
            it.split("\t").last()
        }.filter { it.isNotBlank() }.map {
            Paths.get("$workingDirectory${File.separator}$it").absolutePathString()
        }.distinct()
    }

    override fun getFileInBranch(fileName: String, currentBranch: String, baseBranch: String): File? {
        try {
            if(baseBranch != currentBranch) checkout(baseBranch)

            if (!File(fileName).exists()) return null
            return File(fileName)
        } finally {
            checkout(currentBranch)
        }
    }

    override fun shallowClone(gitRepositoryURI: String, cloneDirectory: File, branchName: String?): SystemGit {
        val evaluatedRepositoryUrl = evaluateEnvVariablesInGitRepoURI(gitRepositoryURI = gitRepositoryURI, environmentVariables = System.getenv())
        val command = buildList {
            // Shallow, single-branch clone options.
            addAll(listOf("clone", "--depth=1", "--single-branch", "--no-tags", "--no-local"))

            // Optional branch selection (defaults to the remote's default branch).
            if (branchName != null) addAll(listOf("--branch", branchName))

            // Source repository URI with environment variables resolved.
            add(evaluatedRepositoryUrl)

            // Destination directory.
            add(cloneDirectory.absolutePath)
        }

        executeWithAuth(*command.toTypedArray())
        if (branchName != null) {
            val checkedOutBranch = SystemGit(cloneDirectory.absolutePath).currentBranch()
            if (checkedOutBranch != branchName) {
                // Ensure the requested ref is a branch, as Git's --branch option also accepts tags.
                throw ContractException("Git cloned '$branchName' as '$checkedOutBranch'. The requested branch must exist as a remote branch.")
            }
        }

        return this
    }

    override fun fetchRemoteBranch(branchName: String): SystemGit = this.also {
        // Shallow fetch of the specified branch, allowing forced remote-tracking ref updates.
        executeWithAuth("fetch", "--depth=1", "--no-tags", "origin", "+refs/heads/$branchName:refs/remotes/origin/$branchName")
    }

    override fun checkoutAndCleanRemoteBranch(branchName: String): SystemGit = this.also {
        // Forced checkout and reset of the local branch to the remote-tracking ref.
        execute(Configuration.gitCommand, "checkout", "--force", "-B", branchName, "refs/remotes/origin/$branchName")

        // Removal of untracked and ignored files and directories.
        execute(Configuration.gitCommand, "clean", "-ffdx")
    }

    override fun gitRoot(): String = execute(Configuration.gitCommand, "rev-parse", "--show-toplevel").trim()
    override fun show(treeish: String, relativePath: String): String =
        execute(Configuration.gitCommand, "show", "${treeish}:${relativePath}")

    override fun workingDirectoryIsGitRepo(): Boolean = try {
        execute(Configuration.gitCommand, "rev-parse", "--is-inside-work-tree").trim() == "true"
    } catch (e: Throwable) {
        false.also {
            logger.debug(
                "This must not be a git dir, got error ${e.javaClass.name}: ${
                    exceptionCauseMessage(
                        e
                    )
                }"
            )
        }
    }

    override fun getChangedFiles(): List<String> {
        val result = execute(Configuration.gitCommand, "status", "--porcelain=1").trim()

        if (result.isEmpty())
            return emptyList()

        return result.lines().map { it.trim().split(" ", limit = 2)[1] }
    }

    override fun relativeGitPath(newerContractPath: String): Pair<SystemGit, String> {
        val gitRoot = File(SystemGit(File(newerContractPath).absoluteFile.parent).gitRoot())
        val git = SystemGit(gitRoot.absolutePath)
        val relativeContractPath = File(newerContractPath).absoluteFile.relativeTo(gitRoot.absoluteFile).path
        return Pair(git, relativeContractPath)
    }

    override fun fileIsInGitDir(newerContractPath: String): Boolean {
        val parentDir = File(newerContractPath).absoluteFile.parentFile.absolutePath
        return SystemGit(workingDirectory = parentDir).workingDirectoryIsGitRepo()
    }

    override fun inGitRootOf(contractPath: String): GitCommand = SystemGit(File(contractPath).parentFile.absolutePath)
    fun getChangesFromMainBranch(mainBranch: String): List<String> {
        return execute(Configuration.gitCommand, "diff", "--name-only", mainBranch).split(System.lineSeparator())
    }

    override fun getRemoteUrl(name: String): String = execute(Configuration.gitCommand, "remote", "get-url", name).trim()

    override fun remoteUrlMatches(url: String, cloneWorkingDirectory: File): Boolean {
        val remoteUrl = getRemoteUrl()
        val configuredUrl = execute(Configuration.gitCommand, "ls-remote", "--get-url", url).trim()
        if (configuredUrl == remoteUrl) {
            return true
        }

        val remotePath = File(remoteUrl)
        val configuredPath = cloneWorkingDirectory.resolve(configuredUrl)
        return (remotePath.exists() && remotePath.isAbsolute) &&
               (configuredPath.exists() && configuredPath.canonicalFile == remotePath.canonicalFile)
    }

    override fun currentBranch(): String {
        return execute(Configuration.gitCommand, "rev-parse", "--abbrev-ref", "HEAD").trim()
    }

    fun getCurrentBranchForMatchBranch(): String {
        // In GitHub Actions, GITHUB_HEAD_REF contains the source branch name for pull requests
        // For push events, it's empty and we fall back to GITHUB_REF_NAME or git command
        val githubHeadRef = System.getenv("GITHUB_HEAD_REF")
        if (!githubHeadRef.isNullOrBlank()) {
            logger.debug("Using GITHUB_HEAD_REF: $githubHeadRef")
            return githubHeadRef
        }
        
        // GITHUB_REF_NAME contains the branch or tag name for push events
        val githubRefName = System.getenv("GITHUB_REF_NAME")
        if (!githubRefName.isNullOrBlank()) {
            logger.debug("Using GITHUB_REF_NAME: $githubRefName")
            return githubRefName
        }
        
        // Fall back to git command for local development
        return currentBranch()
    }

    override fun remoteBranchExists(branchName: String): Boolean {
        return try {
            execute(Configuration.gitCommand, "rev-parse", "--verify", "origin/$branchName")
            true
        } catch (e: NonZeroExitError) {
            false
        }
    }

    override fun currentRemoteBranch(): String {
        val branchStatus = execute(Configuration.gitCommand, "status", "-b", "--porcelain=2").trim()
        val hasUpstream = branchStatus.lines().any { it.startsWith("# branch.upstream") }
        if (hasUpstream) {
            return execute(Configuration.gitCommand, "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}").trim()
        }
        return currentBranch()
    }

    override fun getOriginDefaultBranchName(): String? {
        val defaultBranchRef = try {
            execute(Configuration.gitCommand, "symbolic-ref", "--quiet", "refs/remotes/origin/HEAD").trim()
        } catch (_: NonZeroExitError) {
            return null
        }

        val remotePrefix = "refs/remotes/origin/"
        if (!defaultBranchRef.startsWith(remotePrefix) || defaultBranchRef.length == remotePrefix.length) {
            return null
        }

        return defaultBranchRef.removePrefix(remotePrefix)
    }

    private fun getStashListSize(): Int {
        val output = execute(Configuration.gitCommand, "stash", "list").trim()
        return if (output.isBlank()) 0 else output.lines().size
    }

    override fun detachedHEAD(): String {
        val result = execute(Configuration.gitCommand, "show", "-s", "--pretty=%D", "HEAD")
        return result.trim().split(",")[1].trim()
    }

    override fun getUntrackedFiles(): List<String> {
        val result = execute(Configuration.gitCommand, "ls-files", "--others", "--exclude-standard")
        return result.trim().lines()
            .filter { it.isNotBlank() }
            .map { Paths.get("$workingDirectory${File.separator}$it").absolutePathString() }
    }
}

fun exitErrorMessageContains(exception: NonZeroExitError, snippets: List<String>): Boolean {
    return when (val message = exception.localizedMessage ?: exception.message) {
        null -> false
        else -> snippets.all { snippet -> snippet in message }
    }
}

class NonZeroExitError(error: String, val exitCode:Int) : Throwable(error)
