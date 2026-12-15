package application

import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.*
import io.specmatic.core.config.LoggingConfiguration
import io.specmatic.core.examples.module.*
import io.specmatic.core.examples.server.ScenarioFilter
import io.specmatic.core.log.configureLogging
import io.specmatic.core.log.logger
import io.specmatic.core.overlay.readOverlay
import io.specmatic.core.utilities.capitalizeFirstChar
import io.specmatic.license.core.cli.Category
import io.specmatic.stub.isOpenAPI
import picocli.CommandLine.*
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.atomic.AtomicInteger

private const val SUCCESS_EXIT_CODE = 0
private const val FAILURE_EXIT_CODE = 1

@Command(
    name = "examples",
    mixinStandardHelpOptions = true,
    description = ["Validate inline and externalised examples"],
    subcommands = [ExamplesCommand.Validate::class]
)
@Category("Specmatic core")
class ExamplesCommand : Callable<Int> {

    override fun call(): Int {
        logger.log("Please use one of the subcommands. Use --help to view the list of available subcommands.")
        return FAILURE_EXIT_CODE
    }

    @Command(
        name = "validate",
        mixinStandardHelpOptions = true,
        description = ["Validate the examples"]
    )
    class Validate : Callable<Int> {
        @Option(
            names= ["--filter"],
            description = [
                """Filter tests matching the specified filtering criteria

You can filter tests based on the following keys:
- `METHOD`: HTTP methods (e.g., GET, POST)
- `PATH`: Request paths (e.g., /users, /product)
- `STATUS`: HTTP response status codes (e.g., 200, 400)

You can find all available filters and their usage at:
https://docs.specmatic.io/documentation/contract_tests.html#supported-filters--operators"""
            ],
            required = false
        )
        var filter: String = ""

        @Option(names = ["--contract-file", "--spec-file"], description = ["Contract file path"], required = false)
        var contractFile: File? = null

        @Option(
            names = ["--overlay-file"],
            description = ["Apply a YAML, YML or JSON overlay to --spec-file (or --contract-file) before the implicit overlay. Cannot be used with --specs-dir."]
        )
        val overlayFile: File? = null

        @Option(names = ["--example-file"], description = ["Example file path"], required = false)
        val exampleFile: File? = null

        @Option(names = ["--examples-dir"], description = ["External examples directory path for a single API specification (If you are not following the default naming convention for external examples directory)"], required = false)
        val examplesDir: File? = null

        @Option(names = ["--specs-dir"], description = ["Directory with the API specification files"], required = false)
        val specsDir: File? = null

        @Option(
            names = ["--examples-base-dir"],
            description = ["Base directory which contains multiple external examples directories each named as per the Specmatic naming convention to associate them with the corresponding API specification"],
            required = false
        )
        val examplesBaseDir: File? = null

        @Option(names = ["--debug"], description = ["Debug logs"])
        var verbose = false

        @Option(
            names = ["--filter-name"],
            description = ["Validate examples of only APIs with this value in their name"],
            defaultValue = "\${env:SPECMATIC_FILTER_NAME}",
            hidden = true
        )
        var filterName: String = ""

        @Option(
            names = ["--filter-not-name"],
            description = ["Validate examples of only APIs which do not have this value in their name"],
            defaultValue = "\${env:SPECMATIC_FILTER_NOT_NAME}",
            hidden = true
        )
        var filterNotName: String = ""

        @Option(names = ["--lenient"], description = ["Parse the OpenAPI Specification with leniency"], required = false)
        var lenientMode: Boolean = false

        @Option(
            names = ["--examples-to-validate"],
            description = ["Whether to validate inline, external, or both examples. Options: INLINE, EXTERNAL, BOTH"],
            converter = [ExamplesToValidateConverter::class],
            defaultValue = "BOTH"
        )
        var examplesToValidate: ExamplesToValidate = ExamplesToValidate.BOTH

        enum class ExamplesToValidate { INLINE, EXTERNAL, BOTH }
        class ExamplesToValidateConverter : ITypeConverter<ExamplesToValidate> {
            override fun convert(value: String): ExamplesToValidate {
                return ExamplesToValidate.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
                    ?: throw IllegalArgumentException("Invalid value: $value. Expected one of: ${ExamplesToValidate.entries.joinToString(", ")}")
            }
        }

        private val specmaticConfig by lazy { loadSpecmaticConfigIfAvailableElseDefault() }
        private val exampleValidationModule by lazy { ExampleValidationModule(lenientMode = lenientMode, specmaticConfig = specmaticConfig) }

        override fun call(): Int {
            configureLogger(this.verbose)

            val contract = contractFile
            if (overlayFile != null && (contract == null || specsDir != null)) {
                logger.log("--overlay-file requires --spec-file or --contract-file and cannot be used with --specs-dir")
                return FAILURE_EXIT_CODE
            }

            if (contract != null) {
                val overlayContent = try {
                    overlayFile?.let { readOverlay(it.canonicalPath) }
                } catch (e: Exception) {
                    logger.log(e.message ?: "Cannot read overlay file $overlayFile")
                    return FAILURE_EXIT_CODE
                }
                OpenApiSpecification.checkSpecValidity(contract.canonicalPath, lenientMode, overlayContent)
                val feature = parseContractFileToFeature(
                    contract, specmaticConfig = specmaticConfig, lenientMode = lenientMode, overlayContent = overlayContent.orEmpty()
                )

                if(exampleFile != null) return validateExampleFile(feature, exampleFile)
                if(examplesDir != null) {
                    val (exitCode, validationResults) = validateExamplesDir(feature, examplesDir)

                    printValidationResult(validationResults.exampleValidationResults, "Example directory")
                    return if (exitCode == FAILURE_EXIT_CODE) FAILURE_EXIT_CODE else validationResults.exitCode
                }
                return validateImplicitAndConfigExamples(contract, feature)
            }

            if (specsDir != null && examplesBaseDir != null) {
                logger.log("- Validating associated examples in the directory: ${examplesBaseDir.path}")
                logger.newLine()
                val externalExampleValidationResults = validateAllExamplesAssociatedToEachSpecIn(specsDir, examplesBaseDir)

                logger.newLine()
                logger.log("- Validating associated examples in the directory: ${specsDir.path}")
                logger.newLine()
                val implicitExampleValidationResults = validateAllExamplesAssociatedToEachSpecIn(specsDir, specsDir)

                logger.newLine()
                val summaryTitle = "- Validation summary across all example directories:"
                logger.log("_".repeat(summaryTitle.length))
                logger.log("- Validation summary across all example directories:")
                val allResults = implicitExampleValidationResults + externalExampleValidationResults
                printValidationResult(allResults.ofAllExamples(), "")

                return allResults.exitCode()
            }

            if (specsDir != null) {
                return validateAllExamplesAssociatedToEachSpecIn(specsDir, specsDir).exitCode()
            }

            logger.log("Invalid combination of CLI options. Please refer to the help section using --help command to understand how to use this command")
            return FAILURE_EXIT_CODE
        }

        private fun validateExampleFile(feature: Feature, exampleFile: File): Int {
            try {
                val validationResult = exampleValidationModule.validateExampleWithHooks(feature, exampleFile)

                validationResult.errorMessage?.let {
                    logger.log(it)
                }

                return validationResult.exitCode
            } catch (e: Throwable) {
                logger.log(e, "The provided example ${exampleFile.name} is invalid.")
                return FAILURE_EXIT_CODE
            }
        }

        private fun validateExamplesDir(feature: Feature, examplesDir: File): Pair<Int, ValidationResults> {
            val (externalExampleDir, externalExamples) = ExampleModule(specmaticConfig).loadExternalExamples(examplesDir = examplesDir)
            if (!externalExampleDir.exists()) {
                logger.log("$externalExampleDir does not exist, did not find any files to validate")
                return FAILURE_EXIT_CODE to ValidationResults.forNoExamples()
            }
            if (externalExamples.isEmpty()) {
                logger.log("No example files found in $externalExampleDir")
                return SUCCESS_EXIT_CODE to ValidationResults.forNoExamples()
            }
            return SUCCESS_EXIT_CODE to validateExternalExamples(feature, externalExamples)
        }

        private fun validateAllExamplesAssociatedToEachSpecIn(specsDir: File, examplesBaseDir: File): List<ValidationResults> {
            val ordinal = AtomicInteger(1)
            val allSpecFiles = specsDir.walk().filter(File::isFile).filter { isOpenAPI(it.canonicalPath) }.onEach {
                OpenApiSpecification.checkSpecValidity(it.canonicalPath, lenientMode)
            }

            val validationResults = allSpecFiles.map { specFile ->
                val relativeSpecPath = specsDir.toPath().relativize(specFile.toPath()).toString()
                logger.log("${ordinal.getAndIncrement()}. Validating examples associated to '$relativeSpecPath'...")
                logger.boundary()

                val feature = parseContractFileToFeature(specFile, specmaticConfig = specmaticConfig, lenientMode = lenientMode)
                val inlineExampleValidationResults = validateInlineExamples(feature)
                printValidationResult(inlineExampleValidationResults, "Inline example")
                logger.boundary()

                val associatedExamplesDir = examplesBaseDir.resolve(relativeSpecPath.substringBeforeLast(".").plus("_examples"))
                val externalExampleValidationResult = when {
                    associatedExamplesDir.exists() -> validateExamplesDir(feature, associatedExamplesDir).second
                    else -> ValidationResults.forNoExamples()
                }
                printValidationResult(externalExampleValidationResult.exampleValidationResults, "Example file")
                logger.boundary()

                externalExampleValidationResult.plus(inlineExampleValidationResults)
            }.toList()

            logger.log("Summary:")
            printValidationResult(validationResults.ofAllExamples(), "Overall")
            return validationResults
        }

        private fun validateImplicitAndConfigExamples(contractFile: File, feature: Feature): Int {
            val (validateInline, validateExternal) = getValidateInlineAndValidateExternalFlags()

            val inlineExampleValidationResults =
                if (!validateInline)
                    emptyMap()
                else
                    validateInlineExamples(feature)

            val externalExampleValidationResults =
                if (!validateExternal)
                    ValidationResults.forNoExamples()
                else {
                    val exampleDirs = ExampleModule(specmaticConfig).getExamplesDirPaths(contractFile)
                    val (exitCode, validationResults) = exampleDirs.fold(0 to ValidationResults(emptyMap(), Result.Success())) {  (accCode, accRes), dir ->
                        val (code, res) = validateExamplesDir(feature, dir)
                        maxOf(accCode, code) to accRes.merge(res)
                    }
                    if(exitCode == 1) return exitCode
                    validationResults
                }

            printValidationResult(inlineExampleValidationResults, "Inline example")
            printValidationResult(externalExampleValidationResults.exampleValidationResults, "Example file")

            if (inlineExampleValidationResults.containsOnlyCompleteFailures())
                return FAILURE_EXIT_CODE

            return externalExampleValidationResults.exitCode
        }

        private fun validateInlineExamples(feature: Feature): Map<String, Result> {
            return exampleValidationModule.validateInlineExamples(
                feature,
                examples = feature.inlineNamedStubs,
                scenarioFilter = ScenarioFilter(filterName, filterNotName, filter)
            )
        }

        private fun validateExternalExamples(feature: Feature, externalExamples: List<File>): ValidationResults {
            return exampleValidationModule.validateExamples(
                feature,
                examples = externalExamples,
                scenarioFilter = ScenarioFilter(filterName, filterNotName, filter)
            )
        }

        private fun getValidateInlineAndValidateExternalFlags(): Pair<Boolean, Boolean> {
            return when(examplesToValidate) {
                ExamplesToValidate.BOTH -> true to true
                ExamplesToValidate.INLINE -> true to false
                ExamplesToValidate.EXTERNAL -> false to true
            }
        }

        private fun printValidationResult(validationResults: Map<String, Result>, tag: String) {
            val titleTag = tag.split(" ").joinToString(" ") { if (it.isBlank()) it else it.capitalizeFirstChar() }

            if (validationResults.containsFailuresOrPartialFailures()) {
                logger.boundary()
                logger.log("=============== $titleTag Validation Results ===============")
                validationResults.forEach { (exampleFileName, result) ->
                    if (!result.isSuccess()) {
                        val errorPrefix = if (result.isPartialFailure()) "Warning" else "Error"
                        logger.boundary()
                        logger.log("$errorPrefix(s) found in the $tag - '$exampleFileName':")
                        logger.log(result.reportString())
                    }
                }
            }

            val summaryTitle = "=============== $titleTag Validation Summary ==============="
            logger.boundary()
            logger.log(summaryTitle)
            logger.log(Results(validationResults.values.toList()).summary())
            logger.log("=".repeat(summaryTitle.length))
        }

        private fun Map<String, Result>.containsOnlyCompleteFailures(): Boolean {
            return this.any { it.value is Result.Failure && !it.value.isPartialFailure() }
        }

        private fun Map<String, Result>.containsFailuresOrPartialFailures(): Boolean {
            return this.any { it.value is Result.Failure }
        }

    }

}

private fun configureLogger(verbose: Boolean) {
    configureLogging(LoggingConfiguration.Companion.LoggingFromOpts(debug = verbose))
}
