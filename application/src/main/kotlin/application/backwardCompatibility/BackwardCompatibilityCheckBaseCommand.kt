package application.backwardCompatibility

import io.specmatic.commons.shutdown.CoreShutdownIntent
import io.specmatic.commons.shutdown.ShutdownRegistration
import io.specmatic.commons.shutdown.ShutdownTask
import io.specmatic.commons.shutdown.ShutdownRegistrar
import io.specmatic.core.Feature
import io.specmatic.core.IFeature
import io.specmatic.core.Result
import io.specmatic.core.Results
import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.config.LoggingConfiguration
import io.specmatic.core.generateBackwardCompatibilityReport
import io.specmatic.core.git.GitCommand
import io.specmatic.core.git.SystemGit
import io.specmatic.core.lifecycle.SpecmaticLifecycle
import io.specmatic.core.loadSpecmaticConfigIfAvailableElseDefault
import io.specmatic.core.log.configureLogging
import io.specmatic.core.log.logger
import io.specmatic.license.core.LicenseResolver
import io.specmatic.license.core.LicensedProduct
import io.specmatic.license.core.SpecmaticFeature
import io.specmatic.reporter.backwardcompat.dto.OperationUsageResponse
import io.specmatic.reporter.ctrf.model.CtrfBackwardCompatibilityRecord
import java.io.File
import java.nio.file.Paths
import java.util.ServiceLoader
import java.util.concurrent.Callable
import java.util.regex.Pattern
import kotlin.collections.ArrayDeque
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString

abstract class BackwardCompatibilityCheckBaseCommand(
    @field:picocli.CommandLine.Mixin
    val options: BackwardCompatibilityCheckOptions = BackwardCompatibilityCheckOptions(),
    private val shutdownHookRegistrar: ShutdownRegistrar = SpecmaticLifecycle.shutdownRegistrar,
): Callable<Int> {
    protected val specmaticConfig: SpecmaticConfig by lazy { loadSpecmaticConfigIfAvailableElseDefault() }
    protected val backwardCompConfig by lazy { specmaticConfig.getBackwardCompatibilityConfig() }
    protected val effectiveRepoDir: String by lazy { options.repoDir ?: backwardCompConfig?.repoDirectory ?: "." }
    protected val gitCommand: GitCommand by lazy { SystemGit(workingDirectory = Paths.get(effectiveRepoDir).absolutePathString()) }
    protected val effectiveBaseBranch: String by lazy { options.baseBranch ?: backwardCompConfig?.baseBranch ?: gitCommand.currentRemoteBranch() }
    protected val effectiveTargetPath: String by lazy { options.targetPath ?: backwardCompConfig?.targetPath.orEmpty() }
    protected val effectiveStrictMode: Boolean by lazy { options.strictMode ?: backwardCompConfig?.strictMode ?: false }

    val hook = ServiceLoader.load(BackwardCompatibilityCheckHook::class.java).firstOrNull()

    private val backwardCompatibilityLogger = BackwardCompatibilityCheckLogger()

    private var areLocalChangesStashed = false

    abstract fun checkBackwardCompatibility(oldFeature: IFeature, newFeature: IFeature): BackwardCompatibilityCheckResult
    abstract fun File.isValidFileFormat(): Boolean
    abstract fun File.isValidSpec(): Boolean

    // Discovery may need schema fragments that are not standalone specifications.
    open fun File.isCheckableSpec(): Boolean = isValidSpec()
    abstract fun File.isExternalisedExample(): Boolean
    abstract fun getFeatureFromSpecPath(path: String): IFeature
    protected open fun getFeatureLoadOutcome(path: String): FeatureLoadOutcome {
        return try {
            FeatureLoadOutcome.Loaded(getFeatureFromSpecPath(path))
        } catch (e: Throwable) {
            FeatureLoadOutcome.Failed(e)
        }
    }

    abstract fun getSpecsOfChangedExternalisedExamples(
        filesChangedInCurrentBranch: Set<String>
    ): Set<String>

    open fun regexForMatchingReferred(schemaFileName: String): String = ""
    open fun areExamplesValid(feature: IFeature, which: String): Boolean = true
    open fun getUnusedExamples(feature: IFeature): Set<String> = emptySet()

    final override fun call(): Int {
        configureLogging(LoggingConfiguration.Companion.LoggingFromOpts(debug = options.debugLog))
        options.insightsReportOptions.validate()
        return executeCompatibilityCheck()
    }

    private fun executeCompatibilityCheck(): Int {
        val specsToCheck = getSpecsToCheck()
        if (specsToCheck.isEmpty()) {
            logger.log(CompatibilityReport.emptyReport())
            return 0
        }

        val result = try {
            val originalCheckout = getCurrentBranch()
            registerShutdown(originalCheckout).use {
                runBackwardCompatibilityCheckFor(specsToCheck, effectiveBaseBranch, originalCheckout)
            }
        } catch (e: Throwable) {
            logger.newLine()
            logger.log(e)
            return 1
        }

        logger.log(result.report)
        return result.exitCode
    }

    private fun getSpecsToCheck(): Set<String> {
        val changedFiles = getChangedFilesInCurrentBranch()

        val untrackedFiles = gitCommand.getUntrackedFiles().filter {
            it.contains(Path(effectiveTargetPath).toString()) && File(it).isCheckableSpec() && getSpecsReferringTo(setOf(it)).isEmpty()
        }.toSet()

        if (changedFiles.all.isEmpty() && untrackedFiles.isEmpty()) {
            val newLine = System.lineSeparator()
            logger.log("$newLine No specs were changed, skipping the check.$newLine")
            return emptySet()
        }

        val specsReferringToChangedFiles = getSpecsReferringTo(changedFiles.specs)
            .filter { File(it).isCheckableSpec() }
            .toSet()

        val specsAssociatedWithChangedExternalisedExamples =
            getSpecsOfChangedExternalisedExamples(changedFiles.externalisedExamples)
                .filter { !File(it).exists() || File(it).isCheckableSpec() }
                .toSet()

        val checkableChangedFiles = changedFiles.copy(specs = changedFiles.specs.filter {
            File(it).isCheckableSpec()
        }.toSet())
        val specsToCheck =
            checkableChangedFiles.specs + specsReferringToChangedFiles + specsAssociatedWithChangedExternalisedExamples

        if (specsToCheck.isEmpty() && untrackedFiles.isEmpty()) return emptySet()

        backwardCompatibilityLogger.logFilesToBeCheckedForBackwardCompatibility(
            checkableChangedFiles,
            specsReferringToChangedFiles,
            specsAssociatedWithChangedExternalisedExamples,
            untrackedFiles
        )

        return specsToCheck.map { path -> File(path).canonicalPath }.toSet()
    }

    private fun getChangedFilesInCurrentBranch(): ChangedFiles {
        val changedFiles = gitCommand.getFilesChangedInCurrentBranch(
            effectiveBaseBranch
        ).filter {
            File(it).exists() && File(it).isValidFileFormat()
        }.filter {
            it.contains(Path(effectiveTargetPath).toString())
        }.toSet()

        val externalisedExamples = changedFiles.filter { File(it).isExternalisedExample() }.toSet()
        val specs = changedFiles.filter { it !in externalisedExamples && File(it).isValidSpec() }.toSet()

        return ChangedFiles(
            specs = specs,
            externalisedExamples = externalisedExamples
        )
    }

    open fun getSpecsReferringTo(specFilePaths: Set<String>): Set<String> {
        if (specFilePaths.isEmpty()) return emptySet()
        val specFiles = specFilePaths.map { File(it) }
        val allSpecFileContent = allSpecFiles().associateWith { it.readText() }

        val referringSpecsSoFar = mutableSetOf<File>()
        val queue = ArrayDeque(specFiles)

        while (queue.isNotEmpty()) {
            val combinedPattern = Pattern.compile(
                queue.toSet().joinToString(prefix = "\\b(?:", separator = "|", postfix = ")\\b") { specFile ->
                    regexForMatchingReferred(specFile.name).let { Regex.escape(it) }
                })

            queue.clear()

            val referringSpecs = allSpecFileContent.entries.filter { (specFile, content) ->
                specFile !in referringSpecsSoFar && combinedPattern.matcher(content).find()
            }.map {
                it.key
            }.filter { referringSpecFile ->
                referringSpecsSoFar.add(referringSpecFile)
            }

            queue.addAll(referringSpecs)
        }

        return referringSpecsSoFar.filter {
            it !in specFiles
        }.map {
            it.canonicalPath
        }.toSet()
    }

    internal fun allSpecFiles(): List<File> {
        return File(effectiveRepoDir).walk().toList().filterNot {
            ".git" in it.path
        }.filter { it.isFile && it.isValidFileFormat() }
    }

    private fun getCurrentBranch(): String {
        val branchWithChanges = gitCommand.currentBranch()
        return if (branchWithChanges == HEAD) gitCommand.detachedHEAD() else branchWithChanges
    }

    private fun runBackwardCompatibilityCheckFor(
        files: Set<String>,
        baseBranch: String,
        treeishWithChanges: String
    ): CompatibilityReport {
        val reportStartTime = System.currentTimeMillis()

        try {
            // FIRST PASS: collect results without logging. This includes reading newer/older features and running the lightweight compatibility check.
            val processedSpecs = files.mapNotNull { specFilePath ->
                runBackwardCompatibilityCheckForSpec(specFilePath, baseBranch, treeishWithChanges)
            }

            // SECOND PASS: for all specs that failed the compatibility check, call the potentially long-running ServiceLoader hooks in batches of 5
            val specsValidatedByHook =
                BackwardCompatibilityCheckHookValidator(hook, gitCommand, effectiveRepoDir).validate(processedSpecs)

            // THIRD PASS: do the actual logging and produce final CompatibilityResult list
            val results = specsValidatedByHook.mapIndexed(::logCompatibilityResultAndReturn)

            generateBackwardCompatibilityReport(
                specsValidatedByHook.flatMap { it.reportRecords },
                reportStartTime,
                System.currentTimeMillis(),
                options.insightsReportOptions,
            )

            return CompatibilityReport(results)
        } finally {
            gitCommand.checkout(treeishWithChanges)
        }
    }

    private fun logCompatibilityResultAndReturn(index: Int, processedSpec: ProcessedSpec): CompatibilityResult {
        backwardCompatibilityLogger.logCheckStart(index, processedSpec)

        if (processedSpec.isNewFile) {
            backwardCompatibilityLogger.logNewFile(processedSpec, effectiveBaseBranch)
            return CompatibilityResult.PASSED
        }

        if (processedSpec.backwardCompatibilityResult.successExcludingIgnorableFailures().not()) {
            val (result, verdictMessage) = failedVerdictMessage(processedSpec, hook, effectiveStrictMode, effectiveBaseBranch)
            backwardCompatibilityLogger.logIncompatibleSpec(processedSpec, verdictMessage)
            return result
        }

        backwardCompatibilityLogger.logWipScenarios(processedSpec.backwardCompatibilityResult)
        val exampleValidationStatus = BCCExampleValidationStatus(
            areExamplesInvalid = areExamplesValid(processedSpec.newer, "newer").not(),
            hasUnloadableExamples = processedSpec.unusedExamples.isNotEmpty()
        )
        val (result, verdictMessage) = backwardCompatibleVerdict(exampleValidationStatus)
        backwardCompatibilityLogger.logBackwardCompatibleSpec(
            processedSpec = processedSpec,
            exampleValidationStatus = exampleValidationStatus,
            verdictMessage = verdictMessage
        )

        return result
    }

    private fun backwardCompatibleVerdict(exampleValidationStatus: BCCExampleValidationStatus): Pair<CompatibilityResult, String> {
        return if (exampleValidationStatus.hasErrors) {
            CompatibilityResult.FAILED to
                "(INCOMPATIBLE) The spec is backward compatible but the examples are NOT backward compatible or are INVALID."
        } else {
            CompatibilityResult.PASSED to
                "(COMPATIBLE) The spec is backward compatible with the corresponding spec from $effectiveBaseBranch"
        }
    }

    private fun runBackwardCompatibilityCheckForSpec(
        specFilePath: String,
        baseBranch: String,
        treeishWithChanges: String
    ): ProcessedSpec? {
        try {
            if (with(File(specFilePath)) { exists() && isCheckableSpec().not() }) {
                // skip non-spec files
                return null
            }

            val newer = loadFeatureForBackwardCompatibilityCheck(
                version = "newer",
                branch = treeishWithChanges,
                specFilePath = specFilePath,
            )

            // The newer feature is parsed while the worktree has the current branch files, but below we
            // checkout the base branch before running the comparison. OpenAPI change tracking resolves
            // external refs when scenariosForChangeTracking() is first evaluated, so delaying this until
            // after checkout races with the branch switch and can build the newer fingerprints from the
            // base branch's external files. Materialize it here while the current branch is still checked out.
            (newer as? Feature)?.scenariosForChangeTracking()
            val unusedExamples = getUnusedExamples(newer)

            val repoDirFile = File(effectiveRepoDir).absoluteFile
            val olderFileExists =
                gitCommand.exists(baseBranch, File(specFilePath).relativeTo(repoDirFile).invariantSeparatorsPath)

            if (!olderFileExists) {
                // new file: mark as passed immediately
                return ProcessedSpec(
                    specFilePath = specFilePath,
                    backwardCompatibilityResult = Results(),
                    newer = newer,
                    unusedExamples = unusedExamples,
                    precomputedCompatibilityResult = CompatibilityResult.PASSED,
                    isNewFile = true
                )
            }

            areLocalChangesStashed = gitCommand.stash()
            gitCommand.checkout(baseBranch)

            val older = loadFeatureForBackwardCompatibilityCheck(
                version = "older",
                branch = baseBranch,
                specFilePath = specFilePath,
            )

            val checkResult = checkBackwardCompatibility(older, newer)
            val backwardCompatibilityResult = checkResult.results
            val result =
                if (backwardCompatibilityResult.successExcludingIgnorableFailures()) CompatibilityResult.PASSED else CompatibilityResult.FAILED

            LicenseResolver.utilize(
                product = LicensedProduct.OPEN_SOURCE,
                feature = SpecmaticFeature.BACKWARD_COMPATIBILITY_CHECK,
                protocol = listOfNotNull((older as? Feature)?.protocol)
            )

            return ProcessedSpec(
                specFilePath = specFilePath,
                backwardCompatibilityResult = backwardCompatibilityResult,
                newer = newer,
                unusedExamples = unusedExamples,
                precomputedCompatibilityResult = result,
                isNewFile = false,
                reportRecords = checkResult.reportRecords
            )
        } finally {
            gitCommand.checkout(treeishWithChanges)
            if (areLocalChangesStashed) {
                gitCommand.stashPop()
                areLocalChangesStashed = false
            }
        }
    }

    private fun loadFeatureForBackwardCompatibilityCheck(specFilePath: String, version: String, branch: String): IFeature {
        logger.boundary()
        logger.log("Loading $version specification '$specFilePath' from branch '$branch'")
        logger.boundary()

        return when (val outcome = getFeatureLoadOutcome(specFilePath)) {
            is FeatureLoadOutcome.Failed -> {
                logger.log("Failed to load $version specification '$specFilePath' from branch '$branch', due to following error(s):")
                throw outcome.cause
            }
            is FeatureLoadOutcome.Loaded -> {
                logLoadDiagnostics(version, specFilePath, branch, outcome.diagnostics)
                logger.boundary()
                outcome.feature
            }
        }
    }

    private fun logLoadDiagnostics(version: String, specFilePath: String, branch: String, diagnostics: Result) {
        val failure = diagnostics as? Result.Failure ?: run {
            logger.log("Finished loading $version specification '$specFilePath' from branch '$branch'")
            return
        }

        val severity = if (failure.isPartial) "warning(s)" else "error(s)"
        val continuation = if (failure.isPartial) "" else ", continuing leniently"
        logger.log("Finished loading with $severity for $version specification '$specFilePath' from branch '$branch'$continuation:")
        logger.boundary()
        logger.withIndentation(count = 2) {
            logger.log(failure.reportString())
        }
    }

    protected sealed interface FeatureLoadOutcome {
        data class Failed(val cause: Throwable) : FeatureLoadOutcome
        data class Loaded(val feature: IFeature, val diagnostics: Result = Result.Success()) : FeatureLoadOutcome
    }

    private fun registerShutdown(originalCheckout: String): ShutdownRegistration {
        return shutdownHookRegistrar.register(
            task = ShutdownTask(
                id = "specmatic.bcc",
                intent = CoreShutdownIntent.GENERAL,
                action = {
                    gitCommand.checkout(originalCheckout)
                    if (areLocalChangesStashed) gitCommand.stashPop()
                }
            )
        )
    }

    internal data class ChangedFiles(
        val specs: Set<String>,
        val externalisedExamples: Set<String>
    ) {
        val all: Set<String>
            get() = specs + externalisedExamples
    }

    data class BackwardCompatibilityCheckResult(
        val results: Results,
        val reportRecords: List<CtrfBackwardCompatibilityRecord> = emptyList()
    )

    data class ProcessedSpec(
        val specFilePath: String,
        val backwardCompatibilityResult: Results,
        val newer: IFeature,
        val unusedExamples: Set<String>,
        val precomputedCompatibilityResult: CompatibilityResult,
        val computedCompatibilityCheckHookResult: Pair<CompatibilityResult, List<OperationUsageResponse>?> = Pair(
            CompatibilityResult.UNSPECIFIED, emptyList()
        ),
        val isNewFile: Boolean,
        val reportRecords: List<CtrfBackwardCompatibilityRecord> = emptyList()
    )

    companion object {
        private const val HEAD = "HEAD"

        fun failedVerdictMessage(
            processedSpec: ProcessedSpec, hook: BackwardCompatibilityCheckHook?, strictMode: Boolean, baseBranch: String
        ): Pair<CompatibilityResult, String> {
            val defaultMessage =
                "(INCOMPATIBLE) The changes to the spec are NOT backward compatible with the corresponding spec from $baseBranch"

            return hook?.failedVerdictAndMessage(processedSpec, strictMode)
                ?: Pair(processedSpec.precomputedCompatibilityResult, defaultMessage)
        }
    }
}
