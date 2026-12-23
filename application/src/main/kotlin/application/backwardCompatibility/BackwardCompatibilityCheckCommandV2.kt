package application.backwardCompatibility

import io.specmatic.reporter.parsing.jacksonJsonMapper
import io.specmatic.reporter.parsing.jacksonYamlMapper
import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.conversions.diagnostics.SpecificationDiagnosticHandler
import io.specmatic.core.*
import io.specmatic.core.log.logger
import io.specmatic.core.utilities.cleanBOM
import io.specmatic.core.utilities.exceptionCauseMessage
import io.specmatic.core.utilities.isolateInstanceForInfoLogModification
import io.specmatic.license.core.cli.Category
import io.specmatic.loader.OpenApiSpecCompatibilityChecker
import io.specmatic.reporter.commands.GitReportDefaultValueProvider
import io.specmatic.stub.isOpenAPI
import picocli.CommandLine.Command
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.extension
import kotlin.io.path.pathString

@Command(
    name = "backward-compatibility-check",
    mixinStandardHelpOptions = true,
    description = ["Checks backward compatibility of OpenAPI specifications"],
    defaultValueProvider = GitReportDefaultValueProvider::class,
)
@Category("Specmatic core")
class BackwardCompatibilityCheckCommandV2(options: BackwardCompatibilityCheckOptions = BackwardCompatibilityCheckOptions()): BackwardCompatibilityCheckBaseCommand(options) {
    private val exampleCompatibilityChecker = OpenApiSpecCompatibilityChecker()

    override fun checkBackwardCompatibility(oldFeature: IFeature, newFeature: IFeature): BackwardCompatibilityCheckResult {
        val (results, records) = backwardCompatibilityRecords(oldFeature as Feature, newFeature as Feature, effectiveRepoDir)
        return BackwardCompatibilityCheckResult(results, records)
    }

    companion object {
        private val jsonMapper = jacksonJsonMapper()
        private val yamlMapper = jacksonYamlMapper()
    }

    private fun isYAML(string: String): Boolean {
        return try {
            yamlMapper.readValue(string, Map::class.java)
            true
        } catch (e: Throwable) {
            false
        }
    }

    private fun isJSON(string: String): Boolean {
        return try {
            jsonMapper.readValue(string, Map::class.java)
            true
        } catch (e: Throwable) {
            false
        }
    }

    private fun isAsyncAPI(string: String): Boolean {
        return try {
            val map = yamlMapper.readValue(string, Map::class.java)
            map.containsKey("asyncapi")
        } catch (e: Throwable) {
            false
        }
    }

    override fun File.isValidFileFormat(): Boolean {
        if (this.extension !in CONTRACT_EXTENSIONS) return false

        val content = this.readText().cleanBOM()

        // The current design conflates the collection of changes to specs and examples.
        // This means that we must filter out asyncapi files with a negative check when loading up all files.
        if (isAsyncAPI(content)) {
            return false
        }

        return when (this.extension.lowercase()) {
            "yaml", "yml" -> isYAML(content)
            "json" -> isJSON(content)
            "spec" -> isGherkin(content)
            else -> true
        }
    }

    override fun File.isValidSpec(): Boolean {
        return isValidSpec(this)
    }

    override fun File.isCheckableSpec(): Boolean = OpenApiSpecification.isParsableOpenApiDocument(path)

    override fun File.isExternalisedExample(): Boolean {
        return getParentExamplesDirectory(toPath()) != null && exampleCompatibilityChecker.isCompatibleExample(this)
    }

    private fun isGherkin(content: String): Boolean {
        return try {
            parseGherkinStringToFeature(content)
            true
        } catch (e: Throwable) {
            false
        }
    }

    override fun getFeatureFromSpecPath(path: String): Feature {
        val (feature, _) = parseOpenApiFeature(path)
        return feature.withRepositoryRelativeSpecificationPath(path)
    }

    override fun getFeatureLoadOutcome(path: String): FeatureLoadOutcome {
        return try {
            val (feature, diagnostics) = parseOpenApiFeature(path)
            val featureWithSpecificationPath = feature.withRepositoryRelativeSpecificationPath(path)
            FeatureLoadOutcome.Loaded(featureWithSpecificationPath, diagnostics)
        } catch (e: Throwable) {
            FeatureLoadOutcome.Failed(e)
        }
    }

    private fun parseOpenApiFeature(path: String): Pair<Feature, Result> {
        val parseLogger = logger.isolateInstanceForInfoLogModification()
        if (!isOpenAPI(path, logFailure = false)) parseLogger.disableInfoLogging()

        val specification = OpenApiSpecification.fromFile(
            lenientMode = true,
            logger = parseLogger,
            openApiFilePath = path,
            specmaticConfig = specmaticConfig,
        )

        parseLogger.disableInfoLogging()
        val (feature, diagnostics) = specification.toFeatureWithDiagnostics()
        SpecificationDiagnosticHandler.handle(diagnostics, lenientMode = true, logger = parseLogger)
        return feature to diagnostics.toResultWithFallbackHints()
    }

    private fun Feature.withRepositoryRelativeSpecificationPath(path: String): Feature {
        val specificationPath = File(path).canonicalFile.relativeTo(File(effectiveRepoDir).canonicalFile).invariantSeparatorsPath
        return copy(
            specification = specificationPath,
            scenarios = scenarios.map { it.copy(specification = specificationPath) },
        )
    }

    override fun regexForMatchingReferred(schemaFileName: String) = schemaFileName

    override fun getSpecsOfChangedExternalisedExamples(filesChangedInCurrentBranch: Set<String>): Set<String> {
        return filesChangedInCurrentBranch.flatMap { filePath ->
            val examplesDir = getParentExamplesDirectory(
                path = Paths.get(filePath)
            ) ?: return@flatMap emptyList()

            val parentPath = examplesDir.parent
            val strippedPath = parentPath.resolve(examplesDir.fileName.toString().removeSuffix("_examples"))
            val specFiles = findSpecFiles(strippedPath)

            when {
                specFiles.isNotEmpty() -> specFiles.map { it.toString() }
                else -> listOf("${strippedPath}.yaml")
            }
        }.toSet()
    }

    fun getParentExamplesDirectory(path: Path): Path? {
        return generateSequence(path, Path::getParent).find {
            it.pathString.endsWith("_examples") || it.pathString.endsWith("_tests")
        }
    }

    override fun areExamplesValid(feature: IFeature, which: String): Boolean {
        feature as Feature
        return try {
            feature.validateExamplesOrException()
            true
        } catch (t: Throwable) {
            logger.log(exceptionCauseMessage(t))
            println()
            false
        }
    }

    override fun getUnusedExamples(feature: IFeature): Set<String> {
        feature as Feature
        return feature.loadExternalisedExamplesAndListUnloadableExamples().second
    }

    private fun findSpecFiles(path: Path): List<Path> {
        val extensions = CONTRACT_EXTENSIONS
        return extensions.map { path.resolveSibling(path.fileName.toString() + it) }
            .filter {
                Files.exists(it) && (isOpenAPI(it.pathString) || it.extension in listOf(
                    WSDL,
                    CONTRACT_EXTENSION
                ))
            }
    }
}

internal fun isValidSpec(file: File): Boolean {
    if (file.extension !in CONTRACT_EXTENSIONS) return false
    return OpenApiSpecification.isParsable(file.path)
}
