@file:Suppress("UNCHECKED_CAST", "UNUSED_EXPRESSION")

package io.specmatic.conversions

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.cucumber.messages.types.Step
import io.ktor.http.*
import io.ktor.util.reflect.*
import io.specmatic.conversions.SchemaUtils.mergeResolvedIfJsonSchema
import io.specmatic.conversions.lenient.CollectorContext
import io.specmatic.conversions.diagnostics.SpecificationDiagnosticHandler
import io.specmatic.core.*
import io.specmatic.core.Result.Failure
import io.specmatic.core.log.LogStrategy
import io.specmatic.core.log.logger
import io.specmatic.core.overlay.OverlayMerger
import io.specmatic.core.overlay.OverlayParser
import io.specmatic.core.pattern.*
import io.specmatic.core.pattern.Discriminator
import io.specmatic.core.utilities.toValue
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.NullValue
import io.specmatic.core.value.StringValue
import io.specmatic.core.value.Value
import io.specmatic.core.wsdl.parser.message.MULTIPLE_ATTRIBUTE_VALUE
import io.specmatic.core.wsdl.parser.message.OCCURS_ATTRIBUTE_NAME
import io.specmatic.core.wsdl.parser.message.OPTIONAL_ATTRIBUTE_VALUE
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.mock.ScenarioStub
import io.specmatic.reporter.model.SpecType
import io.specmatic.reporter.parsing.OpenApiParser
import io.specmatic.reporter.parsing.jacksonYamlFactory
import io.swagger.v3.core.util.Json
import io.swagger.v3.core.util.Json31
import io.swagger.v3.oas.models.*
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.examples.Example
import io.swagger.v3.oas.models.headers.Header
import io.swagger.v3.oas.models.media.*
import io.swagger.v3.oas.models.parameters.*
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.responses.ApiResponses
import io.swagger.v3.oas.models.security.OAuthFlow
import io.swagger.v3.oas.models.security.SecurityScheme
import io.swagger.v3.oas.models.servers.Server
import io.swagger.v3.parser.core.models.ParseOptions
import io.swagger.v3.parser.core.models.SwaggerParseResult
import io.swagger.v3.parser.reference.*
import io.swagger.v3.oas.models.media.Discriminator as OpenApiDiscriminator
import io.swagger.v3.parser.util.ClasspathHelper
import org.apache.http.HttpHeaders.AUTHORIZATION
import java.io.File
import java.net.URI
import kotlin.collections.orEmpty

private const val BEARER_SECURITY_SCHEME = "bearer"
private const val BASIC_SECURITY_SCHEME = "basic"

private const val X_SPECMATIC_HINT = "x-specmatic-hint"
private const val HINT_BOUNDARY_TESTING_ENABLED = "boundary_testing_enabled"
private val HINT_VALUE_DELIMITERS = charArrayOf(',')

var missingRequestExampleErrorMessageForTest: String = "WARNING: Ignoring response example named %s for test or stub data, because no associated request example named %s was found."
var missingResponseExampleErrorMessageForTest: String = "WARNING: Ignoring request example named %s for test or stub data, because no associated response example named %s was found."
private const val MISSING_REQUEST_EXAMPLE_ERROR_MESSAGE = "ERROR: Response example named %s has no associated request example named %s."

internal fun missingRequestExampleErrorMessageForTest(exampleName: String): String =
    missingRequestExampleErrorMessageForTest.format(exampleName, exampleName)

internal fun missingRequestExampleErrorMessage(exampleName: String): String =
    MISSING_REQUEST_EXAMPLE_ERROR_MESSAGE.format(exampleName, exampleName)

internal fun responseExampleWithoutRequestWarning(
    exampleName: String,
    responseStatus: Int,
    httpMethod: String,
    openApiPath: String
): String =
    "WARNING: Ignoring $responseStatus response example named $exampleName for ${httpMethod.uppercase()} $openApiPath because the operation has no request parameters or body where a matching named request example can be defined."

internal fun unselected2xxResponseExampleWarning(
    exampleName: String,
    responseStatus: Int,
    httpMethod: String,
    openApiPath: String,
    selectedExampleName: String,
    selectedResponseStatus: Int
): String =
    "WARNING: Ignoring $responseStatus response example named $exampleName for ${httpMethod.uppercase()} $openApiPath. Since the operation has no request parameters or body, there is no way to indicate which response should be triggered by the request. The first example named $selectedExampleName from the first 2xx response with examples ($selectedResponseStatus) will be used."

internal fun missingResponseExampleErrorMessageForTest(exampleName: String): String =
    missingResponseExampleErrorMessageForTest.format(exampleName, exampleName)

private const val SPECMATIC_TEST_WITH_NO_REQ_EX = "SPECMATIC-TEST-WITH-NO-REQ-EX"

data class ParameterWithContext<T: Parameter>(val parameter: T, val collectorContext: CollectorContext)
data class OperationMetadata(
    val tags: List<String> = emptyList(),
    val summary: String = "",
    val description: String = "",
    val operationId: String = ""
)

class OpenApiSpecification(
    private val openApiFilePath: String,
    val parsedOpenApi: OpenAPI,
    private val sourceProvider: String? = null,
    private val sourceRepository: String? = null,
    private val sourceRepositoryBranch: String? = null,
    private val specificationPath: String? = null,
    private val securityConfiguration: SecurityConfiguration? = null,
    private val specmaticConfig: SpecmaticConfig = SpecmaticConfig(),
    private val strictMode: Boolean = false,
    private val lenientMode: Boolean = false,
    private val dictionary: Dictionary = loadDictionary(openApiFilePath, specmaticConfig.getDictionary(), strictMode),
    private val logger: LogStrategy = io.specmatic.core.log.logger,
    private val parseCollectorContext: CollectorContext = CollectorContext(),
    private val exampleDirPaths: List<String> = emptyList(),
    private val jsonPointerSourceMap: Map<String, YamlNodeLocation> = emptyMap(),
    private val changeTrackingSource: OpenApiChangeTrackingSource? = null,
) : IncludedSpecification, ApiSpecification {
    private val extensibleQueryParams: Boolean = specmaticConfig.getExtensibleQueryParams()
    private val preferEscapedSoapAction: Boolean = specmaticConfig.getEscapeSoapAction()
    private val openApiPathTokenizer: TemplateTokenizer = TemplateTokenizer(TemplateTokenizer.openApiPathRegex)

    private val entryFileKey: String = File(openApiFilePath).invariantSeparatorsPath
    private val sourceMapCache: MutableMap<String, Map<String, YamlNodeLocation>> =
        mutableMapOf(entryFileKey to jsonPointerSourceMap)
    private val parsedOpenApiModel: JsonNode by lazy {
        val mapper = if (parsedOpenApi.specVersion == SpecVersion.V31) Json31.mapper() else Json.mapper()
        mapper.valueToTree(parsedOpenApi)
    }

    init {
        StringProviders // Trigger early initialization of StringProviders to ensure all providers are loaded at startup
        logger.log(openApiSpecificationInfo(openApiFilePath, parsedOpenApi))
    }

    companion object {
        private const val X_CONST_EXPLICIT = "x-const-explicit"
        private const val NULL_TYPE = "null"
        private const val OBJECT_TYPE = "object"
        private const val ARRAY_TYPE = "array"
        private const val BINARY_FORMAT = "binary"
        private val jsonMapper = ObjectMapper().apply {
            val module = SimpleModule()
            module.addSerializer(Value::class.java, object : JsonSerializer<Value>() {
                override fun serialize(value: Value, gen: JsonGenerator, serializers: SerializerProvider) {
                    gen.writeRawValue(value.toUnformattedString())
                }
            })

            registerModule(module)
            registerKotlinModule()
        }

        fun patternsFrom(jsonSchema: Map<String, Any?>, schemaName: String = "Schema"): Map<String, Pattern> {
            val definitions = try {
                (jsonSchema[$$"$defs"] as? Map<String, Any>).orEmpty()
            } catch (_: Throwable) {
                emptyMap()
            }

            val openApiMap = mapOf(
                "openapi" to "3.0.1",
                "components" to mapOf(
                    "schemas" to mapOf(
                        schemaName to replaceDefsReferences(jsonSchema)
                    ).plus(definitions)
                ),
            )
            val openApiSpec = fromYAML(
                yamlContent = ObjectMapper().writeValueAsString(openApiMap),
                openApiFilePath = ""
            )

            return openApiSpec.parseUnreferencedSchemas()
        }

        private fun replaceDefsReferences(jsonSchema: Map<String, Any?>): Map<String, Any?> {
            return jsonSchema.mapValues { (key, value) ->
                when (value) {
                    is String -> {
                        when {
                            key == $$"$ref" && value.startsWith($$"#/$defs/") -> value.replace(
                                $$"#/$defs/",
                                "#/components/schemas/"
                            )

                            else -> value
                        }
                    }

                    is Map<*, *> -> replaceDefsReferences(value as Map<String, Any?>)
                    is List<*> -> {
                        value.map { item ->
                            when (item) {
                                is Map<*, *> -> replaceDefsReferences(item as Map<String, Any?>)
                                else -> item
                            }
                        }
                    }

                    else -> value
                }
            }
        }

        fun fromFile(openApiFilePath: String, relativeTo: String = "", lenientMode: Boolean = false): OpenApiSpecification {
            val openApiFile = File(openApiFilePath).let { openApiFile ->
                if (openApiFile.isAbsolute) {
                    openApiFile
                } else {
                    File(relativeTo).canonicalFile.parentFile.resolve(openApiFile)
                }
            }

            return fromFile(openApiFile.canonicalPath, lenientMode)
        }

        fun fromFile(
            openApiFilePath: String,
            relativeTo: String,
            specmaticConfig: SpecmaticConfig,
            lenientMode: Boolean = false
        ): OpenApiSpecification {
            val openApiFile = File(openApiFilePath).let { openApiFile ->
                if (openApiFile.isAbsolute) {
                    openApiFile
                } else {
                    File(relativeTo).canonicalFile.parentFile.resolve(openApiFile)
                }
            }

            return fromFile(openApiFile.canonicalPath, specmaticConfig, lenientMode)
        }

        fun fromFile(openApiFilePath: String, lenientMode: Boolean = false): OpenApiSpecification {
            return fromFile(openApiFilePath, SpecmaticConfig(), lenientMode)
        }

        fun fromFile(
            openApiFilePath: String,
            specmaticConfig: SpecmaticConfig,
            lenientMode: Boolean = false,
            logger: LogStrategy = io.specmatic.core.log.logger,
        ): OpenApiSpecification {
            val specContent = sequenceOf(
                { File(openApiFilePath).readText() },
                { ClasspathHelper.loadFileFromClasspath(openApiFilePath) },
            ).firstNotNullOfOrNull {
                runCatching { it.invoke() }.getOrElse { e ->
                    logger.debug(e, "Failed to read OpenApi Specification")
                    null
                }
            }

            if (specContent == null) throw ContractException(
                errorMessage = "Failed to read OpenApi Specification from $openApiFilePath",
                breadCrumb = openApiFilePath,
            )

            return runCatching {
                fromYAML(
                    logger = logger,
                    yamlContent = specContent,
                    lenientMode = lenientMode,
                    openApiFilePath = openApiFilePath,
                    specmaticConfig = specmaticConfig,
                )
            }.getOrElse { e ->
                // TODO: Fix BackwardCompatibilityCheck to not pass example json as OpenAPI files to avoid fallback here
                logger.debug(e, "Failed to parse specification $openApiFilePath using fromYAML")
                OpenApiSpecification(
                    logger = logger,
                    openApiFilePath = openApiFilePath,
                    specmaticConfig = specmaticConfig,
                    parsedOpenApi = getParsedOpenApi(openApiFilePath)
                )
            }
        }

        fun getParsedOpenApi(openApiFilePath: String): OpenAPI {
            // TODO: This is ignoring parse errors for example it declares asyncapi files as valid and parseable
            // To fix it must check that the returned result has no messages
            return OpenApiParser.parseOpenApiWithExtensions(
                openApiFilePath,
                null,
                resolveExternalReferences()
            ) ?: throw NullPointerException("read(...) must not be null")
        }

        fun isParsable(openApiFilePath: String): Boolean {
            // TODO: This is ignoring parse errors for example it declares asyncapi files as valid and parseable
            // To fix it must check that the returned result has no messages
            return OpenApiParser.parseOpenApiWithExtensions(openApiFilePath, null, resolveExternalReferences()) != null
        }

        fun isParsableOpenApiDocument(openApiFilePath: String): Boolean {
            // Unlike read(), readLocation() does not fall back to parser extensions
            // that can convert ordinary YAML/JSON into an apparent OpenAPI model.
            return OpenApiParser.parseOpenApiV3File(File(openApiFilePath), null, resolveExternalReferences())?.openAPI?.openapi != null
        }

        fun getImplicitOverlayContent(openApiFilePath: String): String {
            return File(openApiFilePath).let { openApiFile ->
                if (!openApiFile.isFile) {
                    return@let ""
                }

                val overlayFile = openApiFile.canonicalFile.parentFile.resolve(openApiFile.nameWithoutExtension + "_overlay.yaml")
                if(overlayFile.isFile) return@let overlayFile.readText()

                return@let ""
            }
        }

        fun checkSpecValidity(openApiFilePath: String, lenientMode: Boolean = false) {
            val preprocessedYaml = preprocessYamlForParser(
                yaml = checkExists(File(openApiFilePath)).readText(),
                collectorContext = CollectorContext()
            )
            val parseResult: SwaggerParseResult = OpenApiParser.parseOpenApiV3Content(
                yamlContent = preprocessedYaml,
                auth = null,
                parseOptions = resolveExternalReferences(),
                location = openApiFilePath,
            )
            if (parseResult.openAPI == null) {
                throw ContractException("Could not parse contract $openApiFilePath, please validate the syntax using https://editor.swagger.io")
            }
            if (!lenientMode && parseResult.messages?.isNotEmpty() == true) {
                throw ContractException(
                    "The OpenAPI file $openApiFilePath was read successfully but with some issues: ${
                        parseResult.messages.joinToString(
                            "\n",
                        )
                    }",
                )
            }
        }

        fun fromYAML(
            yamlContent: String,
            openApiFilePath: String,
            logger: LogStrategy = io.specmatic.core.log.logger,
            sourceProvider: String? = null,
            sourceRepository: String? = null,
            sourceRepositoryBranch: String? = null,
            specificationPath: String? = null,
            securityConfiguration: SecurityConfiguration? = null,
            specmaticConfig: SpecmaticConfig = SpecmaticConfig(),
            overlayContent: String = "",
            strictMode: Boolean = false,
            lenientMode: Boolean = false,
            exampleDirPaths: List<String> = emptyList()
        ): OpenApiSpecification {
            val collectorContext = CollectorContext()
            val implicitOverlayFile = getImplicitOverlayContent(openApiFilePath)
            val mergedYaml = yamlContent.applyOverlay(overlayContent).applyOverlay(implicitOverlayFile)
            val preprocessedYaml = preprocessYamlForParser(mergedYaml, collectorContext)

            val parseResult = parseWithReferences(
                preprocessedYaml,
                openApiFilePath.replace("\\", "/"),
                hasOverlay = mergedYaml != yamlContent,
            )
            val parsedOpenApi: OpenAPI? = parseResult.openAPI

            if (parsedOpenApi == null) {
                logger.log("FATAL: Failed to parse OpenAPI from file $openApiFilePath after preprocessing additionalProperties\n\n$preprocessedYaml")

                printMessages(parseResult, logger)

                throw ContractException("Could not parse contract $openApiFilePath, please validate the syntax using https://editor.swagger.io")
            } else if (parseResult.messages?.isNotEmpty() == true) {
                logger.boundary()
                logger.log("WARNING: The OpenAPI file $openApiFilePath was read successfully but with some issues")

                logger.withIndentation(2) {
                    printMessages(parseResult, logger)
                }
                logger.boundary()
            }

            val jsonPointerSourceMap = JsonPointerSourceMap(mergedYaml).build()

            return OpenApiSpecification(
                openApiFilePath,
                parsedOpenApi,
                sourceProvider,
                sourceRepository,
                sourceRepositoryBranch,
                specificationPath,
                securityConfiguration,
                specmaticConfig,
                strictMode = strictMode,
                lenientMode = lenientMode,
                logger = logger,
                parseCollectorContext = collectorContext,
                exampleDirPaths = exampleDirPaths,
                jsonPointerSourceMap = jsonPointerSourceMap,
                changeTrackingSource = OpenApiChangeTrackingSource(
                    yamlContent = preprocessedYaml,
                    openApiFilePath = openApiFilePath.replace("\\", "/"),
                    lenientMode = lenientMode,
                ),
            )
        }

        internal fun fromYAMLForChangeTracking(
            yamlContent: String,
            openApiFilePath: String,
            specmaticConfig: SpecmaticConfig = SpecmaticConfig(),
            strictMode: Boolean = false,
            lenientMode: Boolean = false,
            logger: LogStrategy = io.specmatic.core.log.logger,
            exampleDirPaths: List<String> = emptyList(),
        ): OpenApiSpecification {
            val parseResult: SwaggerParseResult =
                OpenApiParser.parseOpenApiV3Content(
                    yamlContent = yamlContent,
                    auth = null,
                    parseOptions = resolveFullyReferences(),
                    location = openApiFilePath.replace("\\", "/")
                )
            val parsedOpenApi: OpenAPI = parseResult.openAPI
                ?: throw ContractException("Could not parse contract $openApiFilePath for change tracking, please validate the syntax using https://editor.swagger.io")

            return OpenApiSpecification(
                openApiFilePath,
                parsedOpenApi,
                logger = logger,
                specmaticConfig = specmaticConfig,
                strictMode = strictMode,
                lenientMode = lenientMode,
                exampleDirPaths = exampleDirPaths,
            )
        }

        fun loadDictionary(openApiFilePath: String, dictionaryPathFromConfig: String?, strictMode: Boolean = false): Dictionary {
            val dictionaryFile = getDictionaryFile(File(openApiFilePath), dictionaryPathFromConfig)
            return if (dictionaryFile != null) Dictionary.from(dictionaryFile, strictMode) else Dictionary.empty(strictMode)
        }

        private fun getDictionaryFile(openApiFile: File, dictionaryPathFromConfig: String?): File? {
            if (!dictionaryPathFromConfig.isNullOrEmpty()) return File(dictionaryPathFromConfig)

            val implicitPaths = sequenceOf("_dictionary.yml", "_dictionary.yaml", "_dictionary.json")
            return implicitPaths.map {
                openApiFile.canonicalFile.parentFile.resolve(openApiFile.nameWithoutExtension + it)
            }.firstOrNull(File::exists)
        }

        private fun printMessages(parseResult: SwaggerParseResult, loggerForErrors: LogStrategy) {
            parseResult.messages.filterNotNull().let { message ->
                if (message.isNotEmpty()) {
                    val parserMessages = parseResult.messages.joinToString(System.lineSeparator()) { "- $it" }
                    loggerForErrors.log(parserMessages)
                }
            }
        }

        private fun parseWithReferences(yaml: String, location: String, hasOverlay: Boolean): SwaggerParseResult {
            val options = resolveExternalReferences()
            if (hasOverlay && location.isNotBlank() && System.getenv("disableOas31Resolve").isNullOrBlank()) {
                val root = yamlPreprocessorMapper.readTree(yaml)
                if (root?.path("openapi")?.asText()?.startsWith("3.1") == true) {
                    val parsed = OpenApiParser.parseOpenApiV3Content(yaml, null, ParseOptions(), location)
                    if (parsed.openAPI != null) {
                        val dereferencer = object : OpenAPIDereferencer31() {
                            override fun buildReferenceVisitorWithContext(
                                context: DereferencerContext,
                                reference: Reference,
                                traverser: Traverser,
                            ): ReferenceVisitor {
                                // Swagger otherwise reloads the original file for references to the root document.
                                reference.jsonNode(root)
                                reference.referenceSet[ReferenceUtils.toBaseURI(reference.uri)] = reference
                                return super.buildReferenceVisitorWithContext(context, reference, traverser)
                            }
                        }
                        dereferencer.dereference(
                            DereferencerContext(parsed, null, location, options, null, null, true),
                            emptyList<OpenAPIDereferencer31>().iterator(),
                        )
                    }
                    return parsed
                }
            }
            return OpenApiParser.parseOpenApiV3Content(yaml, null, options, location)
        }

        private fun resolveExternalReferences(): ParseOptions {
            return ParseOptions().also {
                it.isResolve = true
                it.isResolveRequestBody = true
                it.isResolveResponses = true
            }
        }

        private fun resolveFullyReferences(): ParseOptions {
            return resolveExternalReferences().also {
                it.isResolveFully = true
            }
        }

        private val yamlPreprocessorMapper: ObjectMapper by lazy {
            ObjectMapper(
                jacksonYamlFactory()
                    .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER),
            ).registerKotlinModule()
        }

        private fun preprocessYamlForParser(yaml: String, collectorContext: CollectorContext): String {
            if (yaml.isBlank()) return yaml

            return try {
                val root = yamlPreprocessorMapper.readTree(yaml) ?: return yaml
                inlinePathItemReferences(root)
                removeInvalidAdditionalProperties(root, collectorContext = collectorContext)
                yamlPreprocessorMapper.writeValueAsString(root)
            } catch (exception: Exception) {
                logger.debug("Skipping OpenAPI preprocessing due to error: ${exception.message}")
                yaml
            }
        }

        @Suppress("unused")
        private fun preprocessYamlForAdditionalProperties(yaml: String, collectorContext: CollectorContext): String {
            return preprocessYamlForParser(yaml, collectorContext)
        }

        private fun inlinePathItemReferences(root: JsonNode) {
            val openApiVersion = root.get("openapi")?.asText()?.trim().orEmpty()
            val componentsNode = root.get("components") as? ObjectNode ?: return
            if (componentsNode.get("pathItems") !is ObjectNode) return
            val pathsNode = root.get("paths") as? ObjectNode ?: return

            val pathNames = pathsNode.fieldNames().asSequence().toList()
            pathNames.forEach { pathName ->
                val pathNode = pathsNode.get(pathName) as? ObjectNode ?: return@forEach
                val ref = pathNode.get($$"$ref")?.asText() ?: return@forEach
                if (!ref.startsWith("#/components/pathItems/")) return@forEach

                val referencedPathItem = root.at(ref.removePrefix("#"))
                if (referencedPathItem !is ObjectNode || referencedPathItem.isMissingNode) return@forEach

                val resolvedPathItem = referencedPathItem.deepCopy<ObjectNode>()
                val inlineFieldNames = pathNode.fieldNames().asSequence().toList()
                inlineFieldNames.forEach { fieldName ->
                    if (fieldName != $$"$ref") {
                        val fieldValue = pathNode.get(fieldName)
                        if (fieldValue != null) {
                            resolvedPathItem.set<JsonNode>(fieldName, fieldValue.deepCopy())
                        }
                    }
                }

                pathsNode.set<ObjectNode>(pathName, resolvedPathItem)
            }

            if (openApiVersion.startsWith("3.0")) {
                componentsNode.remove("pathItems")
                if (componentsNode.size() == 0) {
                    (root as? ObjectNode)?.remove("components")
                }
            }
        }

        private fun removeInvalidAdditionalProperties(node: JsonNode?, skipProcessing: Boolean = false, collectorContext: CollectorContext) {
            if (node == null || skipProcessing) return

            when (node) {
                is ObjectNode -> {
                    if (node.has("additionalProperties") && shouldRemoveAdditionalProperties(node.get("type"))) {
                        val typeDescription = node.get("type")?.let { typeNode ->
                            when {
                                typeNode.isTextual -> typeNode.asText()
                                typeNode.isNull -> "null"
                                else -> typeNode.toString()
                            }
                        } ?: "unspecified"
                        collectorContext.at("additionalProperties").record(
                            isWarning = true,
                            ruleViolation = OpenApiLintViolations.INVALID_ADDITIONAL_PROPERTIES_USAGE,
                            message = "additionalProperties should only be defined for object schema, found for type \"$typeDescription\", this will be ignored, Please remove it.",
                        )
                        node.remove("additionalProperties")
                    }

                    val fieldNames = node.fieldNames()
                    while (fieldNames.hasNext()) {
                        val fieldName = fieldNames.next()
                        val value = node.get(fieldName)
                        val shouldSkipChild = fieldName == "example" || fieldName == "examples"
                        val childContext = collectorContext.at(fieldName)
                        removeInvalidAdditionalProperties(value, shouldSkipChild, childContext)
                    }
                }

                is ArrayNode -> {
                    node.forEachIndexed { index, element ->
                        val childContext = collectorContext.at(index)
                        removeInvalidAdditionalProperties(element ,collectorContext = childContext)
                    }
                }
            }
        }

        private fun shouldRemoveAdditionalProperties(typeNode: JsonNode?): Boolean {
            if (typeNode == null) return false

            if (typeNode.isTextual) {
                return !typeNode.asText().equals(OBJECT_TYPE, ignoreCase = true)
            }

            return true
        }

        fun String.applyOverlay(overlayContent: String): String {
            if(overlayContent.isBlank())
                return this

            return OverlayMerger().merge(this, OverlayParser.parse(overlayContent))
        }

        internal fun Any?.toOpenApiExampleString(): String {
            if (this == null || (this is JsonNode && this.isNull)) return ""
            return when (this) {
                is JsonNode -> if (isContainerNode) toString() else asText()
                is Sequence<*> -> jsonMapper.writeValueAsString(toList())
                is String, is Char, is Number, is Boolean, is Enum<*> -> toString()
                else -> jsonMapper.writeValueAsString(this)
            }
        }
    }

    val patterns = mutableMapOf<String, Pattern>()
    val protocol = SpecmaticProtocol.HTTP

    fun isOpenAPI31(): Boolean {
        return parsedOpenApi.openapi.startsWith("3.1")
    }

    fun toFeature(): Feature {
        val (feature, diagnostics) = toFeatureWithDiagnostics()
        SpecificationDiagnosticHandler.handle(diagnostics, lenientMode, logger)
        return feature
    }

    /**
     * Changes to validation can affect both error messages and recovery. Check these together with
     * rejection in [toFeature]: errors should explain what was wrong with the original input, even
     * when recovery changes it to produce a usable pattern.
     */
    fun toFeatureLenient(): Pair<Feature, Result> {
        val (feature, diagnostics) = toFeatureWithDiagnostics()
        return Pair(feature, diagnostics.toResultWithFallbackHints())
    }

    fun toFeatureWithDiagnostics(): Pair<Feature, io.specmatic.conversions.diagnostics.SpecificationDiagnostics> {
        val rootContext = CollectorContext().combineImmutable(parseCollectorContext)
        val name = File(openApiFilePath).name

        val (scenarioInfos, inlineExamples) = toScenarioInfos(rootContext)
        val unreferencedSchemaPatterns = parseUnreferencedSchemas(rootContext)
        val updatedScenarios = scenarioInfos.map {
            Scenario(it).copy(
                dictionary = dictionary.plus(specmaticConfig.parsedDefaultPatternValues()),
                attributeSelectionPattern = specmaticConfig.getAttributeSelectionPattern(),
                patterns = it.patterns + unreferencedSchemaPatterns
            )
        }

        val feature = Feature.from(
            updatedScenarios, name = name, path = openApiFilePath, sourceProvider = sourceProvider,
            sourceRepository = sourceRepository,
            sourceRepositoryBranch = sourceRepositoryBranch,
            specification = specificationPath,
            inlineExamples = inlineExamples,
            specmaticConfig = specmaticConfig,
            strictMode = strictMode,
            protocol = protocol,
            exampleDirPaths = exampleDirPaths,
            changeTrackingSource = changeTrackingSource,
            externalReferenceFiles = externalReferenceFiles,
        )

        return Pair(feature, rootContext.toCollector().toDiagnostics())
    }

    fun parseUnreferencedSchemas(): Map<String, Pattern> {
        val context = CollectorContext()
        val patterns = parseUnreferencedSchemas(context)
        SpecificationDiagnosticHandler.handle(context.toCollector().toDiagnostics(), lenientMode, logger)
        return patterns
    }

    fun parseUnreferencedSchemas(rootContext: CollectorContext): Map<String, Pattern> {
        val componentSchemasContext = rootContext.at("components").at("schemas")
        return openApiSchemas().filterNot { withPatternDelimiters(it.key) in patterns }.map {
            val schemaContext = componentSchemasContext.at(it.key)
            withPatternDelimiters(it.key) to runCatching {
                toSpecmaticPattern(
                    schema = it.value,
                    typeStack = emptyList(),
                    patternName = it.key,
                    collectorContext = schemaContext
                )
            }.getOrElse { e ->
                schemaContext.recordException(
                    message = "Could not parse schema \"${it.key}\"",
                    exception = e,
                    fallbackHint = "Accepting any value instead of validating against schema \"${it.key}\"."
                )
                AnythingPattern
            }
        }.toMap()
    }

    fun getServers(): List<Server> {
        return parsedOpenApi.servers.orEmpty()
    }

    override fun toScenarioInfos(): Pair<List<ScenarioInfo>, List<NamedStub>> {
        val rootContext = CollectorContext()
        val scenarioInfos = toScenarioInfos(rootContext)
        SpecificationDiagnosticHandler.handle(rootContext.toCollector().toDiagnostics(), lenientMode, logger)
        return scenarioInfos
    }

    fun toScenarioInfos(rootContext: CollectorContext): Pair<List<ScenarioInfo>, List<NamedStub>> {
        val (
            scenarioInfos: List<ScenarioInfo>,
            examplesAsExpectations: List<NamedStub>
        ) = openApiToScenarioInfos(rootContext)

        return scenarioInfos.filter { it.httpResponsePattern.status > 0 } to examplesAsExpectations
    }

    override fun matches(specmaticScenarioInfo: ScenarioInfo, steps: List<Step>): List<ScenarioInfo> {
        val (openApiScenarioInfos, _) = openApiToScenarioInfos(CollectorContext())
        if (openApiScenarioInfos.isEmpty() || steps.isEmpty()) return listOf(specmaticScenarioInfo)
        val result: MatchingResult<Pair<ScenarioInfo, List<ScenarioInfo>>> =
            specmaticScenarioInfo to openApiScenarioInfos to ::matchesPath then ::matchesMethod then ::matchesStatus then ::updateUrlMatcher otherwise ::handleError
        when (result) {
            is MatchFailure -> throw ContractException(result.error.message)
            is MatchSuccess -> return result.value.second
        }
    }

    private fun matchesPath(parameters: Pair<ScenarioInfo, List<ScenarioInfo>>): MatchingResult<Pair<ScenarioInfo, List<ScenarioInfo>>> {
        val (specmaticScenarioInfo, openApiScenarioInfos) = parameters

        // exact + exact   -> values should be equal
        // exact + pattern -> error
        // pattern + exact -> pattern should match exact
        // pattern + pattern -> both generated concrete values should be of same type

        val resolver = Resolver(newPatterns = patterns)
        val matchingScenarioInfos = specmaticScenarioInfo.matchesGherkinWrapperPath(openApiScenarioInfos, this, resolver)
        return when {
            matchingScenarioInfos.isEmpty() -> MatchFailure(
                Failure(
                    """Scenario: "${specmaticScenarioInfo.scenarioName}" PATH: "${
                        specmaticScenarioInfo.httpRequestPattern.httpPathPattern!!.generate(Resolver())
                    }" is not as per included wsdl / OpenApi spec"""
                )
            )

            else -> MatchSuccess(specmaticScenarioInfo to matchingScenarioInfos)
        }
    }

    override fun patternMatchesExact(
        wrapperURLPart: URLPathSegmentPattern,
        openapiURLPart: URLPathSegmentPattern,
        resolver: Resolver,
    ): Boolean {
        val valueFromWrapper = (wrapperURLPart.pattern as ExactValuePattern).pattern

        val valueToMatch: Value =
            if (valueFromWrapper is StringValue) {
                openapiURLPart.pattern.parse(valueFromWrapper.toStringLiteral(), resolver)
            } else {
                wrapperURLPart.pattern.pattern
            }

        return openapiURLPart.pattern.matches(valueToMatch, resolver) is Result.Success
    }

    override fun exactValuePatternsAreEqual(
        openapiURLPart: URLPathSegmentPattern,
        wrapperURLPart: URLPathSegmentPattern
    ) =
        (openapiURLPart.pattern as ExactValuePattern).pattern.toStringLiteral() == (wrapperURLPart.pattern as ExactValuePattern).pattern.toStringLiteral()

    private fun matchesMethod(parameters: Pair<ScenarioInfo, List<ScenarioInfo>>): MatchingResult<Pair<ScenarioInfo, List<ScenarioInfo>>> {
        val (specmaticScenarioInfo, openApiScenarioInfos) = parameters

        val matchingScenarioInfos =
            openApiScenarioInfos.filter { it.httpRequestPattern.method == specmaticScenarioInfo.httpRequestPattern.method }

        return when {
            matchingScenarioInfos.isEmpty() -> MatchFailure(
                Failure(
                    """Scenario: "${specmaticScenarioInfo.scenarioName}" METHOD: "${
                        specmaticScenarioInfo.httpRequestPattern.method
                    }" is not as per included wsdl / OpenApi spec"""
                )
            )

            else -> MatchSuccess(specmaticScenarioInfo to matchingScenarioInfos)
        }
    }

    private fun matchesStatus(parameters: Pair<ScenarioInfo, List<ScenarioInfo>>): MatchingResult<Pair<ScenarioInfo, List<ScenarioInfo>>> {
        val (specmaticScenarioInfo, openApiScenarioInfos) = parameters

        val matchingScenarioInfos =
            openApiScenarioInfos.filter { it.httpResponsePattern.status == specmaticScenarioInfo.httpResponsePattern.status }

        return when {
            matchingScenarioInfos.isEmpty() -> MatchFailure(
                Failure(
                    """Scenario: "${specmaticScenarioInfo.scenarioName}" RESPONSE STATUS: "${
                        specmaticScenarioInfo.httpResponsePattern.status
                    }" is not as per included wsdl / OpenApi spec"""
                )
            )

            else -> MatchSuccess(specmaticScenarioInfo to matchingScenarioInfos)
        }
    }

    private fun updateUrlMatcher(parameters: Pair<ScenarioInfo, List<ScenarioInfo>>): MatchingResult<Pair<ScenarioInfo, List<ScenarioInfo>>> {
        val (specmaticScenarioInfo, openApiScenarioInfos) = parameters

        return MatchSuccess(specmaticScenarioInfo to openApiScenarioInfos.map { openApiScenario ->
            val queryPattern = openApiScenario.httpRequestPattern.httpQueryParamPattern.queryPatterns
            val resolver = Resolver(newPatterns = openApiScenario.patterns)
            val zippedPathPatterns = openApiScenario.httpRequestPattern.httpPathPattern
                ?.zipWithExpandedPathSegments(specmaticScenarioInfo.httpRequestPattern.httpPathPattern ?: return@map openApiScenario, resolver)
                ?: emptyList()

            val pathPatterns = zippedPathPatterns.map { (fromOpenApi, fromWrapper) ->
                if (fromWrapper.pattern is ExactValuePattern)
                    fromWrapper
                else
                    fromOpenApi.copy(key = fromWrapper.key)
            }

            val httpPathPattern =
                HttpPathPattern(pathPatterns, openApiScenario.httpRequestPattern.httpPathPattern?.toInternalPath() ?: "")
            val existingQueryParamPattern = openApiScenario.httpRequestPattern.httpQueryParamPattern
            val httpQueryParamPattern = HttpQueryParamPattern(
                queryPattern,
                additionalProperties = existingQueryParamPattern.additionalProperties,
                extensibleQueryParams = existingQueryParamPattern.extensibleQueryParams,
                formExplodedObjectQueryParams = existingQueryParamPattern.formExplodedObjectQueryParams,
                parameterPointers = existingQueryParamPattern.parameterPointers,
                collisionGroupsByWireKey = existingQueryParamPattern.collisionGroupsByWireKey
            )

            val httpRequestPattern = openApiScenario.httpRequestPattern.copy(
                httpPathPattern = httpPathPattern,
                httpQueryParamPattern = httpQueryParamPattern
            )
            openApiScenario.copy(httpRequestPattern = httpRequestPattern)
        })
    }

    private data class RequestExample(val request: HttpRequest, val sourcePointer: String)
    private data class RequestPatternsData(
        val requestPattern: HttpRequestPattern,
        val examples: Map<String, List<HttpRequest>>,
        val original: Pair<String, MediaType>? = null,
        val sourcePointer: String,
    )

    private data class ParsedOperation(
        val scenarioInfos: List<ScenarioInfo>,
        val inlineExamples: List<NamedStub>,
        val unusedRequestExampleNames: Set<String>
    )

    private data class ResponseExampleIdentifier(val status: Int, val name: String) {
        fun matches(responseExample: HttpResponse, exampleName: String): Boolean =
            responseExample.status == status && exampleName == name
    }

    private data class NoBodyExampleUpdate(
        val additionalInlineExamples: List<NamedStub>,
        val updatedScenarioInfos: List<ScenarioInfo>
    )

    private fun openApiToScenarioInfos(rootContext: CollectorContext): Pair<List<ScenarioInfo>, List<NamedStub>> {
        val pathsContext = rootContext.at("paths")
        val allPathPatternsGroupedByMethod = allPathPatternsGroupedByMethod(pathsContext)

        val data: List<ParsedOperation> =
            openApiPaths().flatMap { (openApiPath, pathItem) ->
                val methodsForPath = openApiOperations(pathItem).keys.map(String::uppercase).toSet()
                openApiOperations(pathItem).map { (httpMethod, openApiOperation) ->
                    logger.debug("${System.lineSeparator()}Processing $httpMethod $openApiPath")

                    val methodContext = pathsContext.at(openApiPath).at(httpMethod.lowercase())
                    val parameters = (pathItem.parameters.orEmpty() + openApiOperation.parameters.orEmpty()).distinctByNameAndLocation(methodContext)
                    val queryParameterPointers = buildParameterPointers(openApiPath, httpMethod, "query", pathItem.parameters, openApiOperation.parameters, methodContext)
                    val requestHeaderPointers = buildParameterPointers(openApiPath, httpMethod, "header", pathItem.parameters, openApiOperation.parameters, methodContext)
                    val pathParameterPointers = buildParameterPointers(openApiPath, httpMethod, "path", pathItem.parameters, openApiOperation.parameters, methodContext)
                    val specmaticPathParam = toSpecmaticPathParam(
                        openApiPath = openApiPath,
                        parameters = parameters,
                        otherPathPatterns = allPathPatternsGroupedByMethod[httpMethod].orEmpty(),
                        collectorContext = methodContext,
                        parameterPointers = pathParameterPointers.mapValues { "${it.value}/name" }
                    )

                    val specmaticQueryParam = toSpecmaticQueryParam(
                        parameters = parameters,
                        collectorContext = methodContext,
                        extensibleQueryParams = extensibleQueryParams,
                        parameterPointers = queryParameterPointers
                    )
                    val httpResponsePatterns: List<ResponsePatternData> = attempt(breadCrumb = "$httpMethod $openApiPath -> RESPONSE") {
                        toHttpResponsePatterns(
                            responses = openApiOperation.responses,
                            collectorContext = methodContext,
                            openApiPath = openApiPath,
                            httpMethod = httpMethod
                        )
                    }
                    httpResponsePatterns.forEach {
                        recordMethodNotAllowedResponseWithoutDisallowedMethod(methodContext, httpMethod, openApiPath, methodsForPath, it)
                    }

                    val first2xxResponseStatus =
                        httpResponsePatterns.filter { it.responsePattern.status.toString().startsWith("2") }
                            .minOfOrNull { it.responsePattern.status }

                    val firstAvailable2xxResponseExample = httpResponsePatterns.asSequence()
                        .filter { it.responsePattern.status.toString().startsWith("2") && it.examples.isNotEmpty() }
                        .map { ResponseExampleIdentifier(it.responsePattern.status, it.examples.keys.first()) }
                        .firstOrNull()

                    val firstNoBodyResponseStatus =
                        httpResponsePatterns.filter { it.responsePattern.body is NoBodyPattern }
                            .minOfOrNull { it.responsePattern.status }

                    val httpResponsePatternsGrouped = httpResponsePatterns.groupBy { it.responsePattern.status }

                    val httpRequestPatterns: List<RequestPatternsData> =
                        attempt("In $httpMethod $openApiPath request") {
                            toHttpRequestPatterns(
                                httpPathPattern = specmaticPathParam,
                                httpQueryParamPattern = specmaticQueryParam,
                                parameters = parameters,
                                httpMethod = httpMethod,
                                operation = openApiOperation,
                                collectorContext = methodContext,
                                openApiPath = openApiPath,
                                requestHeaderPointers = requestHeaderPointers
                            )
                        }

                    val canContainNamedRequestExample =
                        parameters.isNotEmpty() || httpRequestPatterns.any { it.original != null }

                    val httpRequestPatternDataGroupedByContentType = httpRequestPatterns.groupBy {
                        it.requestPattern.headersPattern.contentType
                    }

                    val requestMediaTypes = httpRequestPatternDataGroupedByContentType.keys
                    val undeclaredRequestVariantMetadata = UndeclaredRequestVariantMetadata(
                        methodsForPath = methodsForPath,
                        requestContentTypesForOperation = requestMediaTypes.filterNotNull().toSet()
                    )

                    val requestResponsePairs = httpResponsePatternsGrouped.flatMap { (status, responses) ->
                        val responsesGrouped = responses.groupBy {
                            it.responsePattern.headersPattern.contentType
                        }

                        if (status == HttpStatusCode.UnsupportedMediaType.value) {
                            responses.map { responsePatternData ->
                                httpRequestPatterns.first() to responsePatternData
                            }
                        } else if (responsesGrouped.keys.filterNotNull().toSet() == requestMediaTypes.filterNotNull().toSet()) {
                            responsesGrouped.map { (contentType, responsesData) ->
                                httpRequestPatternDataGroupedByContentType.getValue(contentType)
                                    .single() to responsesData.single()
                            }
                        } else {
                            responses.flatMap { responsePatternData ->
                                httpRequestPatterns.map { requestPatternData ->
                                    requestPatternData to responsePatternData
                                }
                            }
                        }

                    }.onEach { (requestPatternData, responsePatternData) ->
                        warnIfAcceptHeaderDoesNotAllowResponseContentType(
                            requestPattern = requestPatternData.requestPattern,
                            responsePattern = responsePatternData.responsePattern,
                            collectorContext = methodContext
                        )
                    }

                    val scenarioInfos = requestResponsePairs.map { (requestPatternData, responsePatternData) ->
                        val (httpRequestPattern, requestExamples: Map<String, List<HttpRequest>>, openApiRequest) = requestPatternData
                        val (response, _: MediaType, httpResponsePattern, responseExamples: Map<String, HttpResponse>) = responsePatternData

                        val specmaticExampleRows: List<Row> =
                            testRowsFromExamples(
                                responseExamples,
                                requestExamples,
                                openApiOperation,
                                parameters,
                                openApiRequest,
                                first2xxResponseStatus,
                                firstAvailable2xxResponseExample,
                                canContainNamedRequestExample,
                                httpMethod,
                                openApiPath,
                                httpRequestPattern.nestedObjectQueryParamsByName(),
                                httpRequestPattern.httpQueryParamPattern.queryPatterns
                            )
                        val scenarioName = scenarioName(openApiOperation, response, httpRequestPattern)

                        val ignoreFailure = openApiOperation.tags.orEmpty().map { it.trim() }.contains("WIP")

                        val rowsToBeUsed: List<Row> = specmaticExampleRows

                        val operationMetadata = OperationMetadata(
                            tags = openApiOperation.tags.orEmpty(),
                            summary = openApiOperation.summary.orEmpty(),
                            description = openApiOperation.description.orEmpty(),
                            operationId = openApiOperation.operationId.orEmpty()
                        )

                        ScenarioInfo(
                            scenarioName = scenarioName,
                            patterns = patterns.toMap(),
                            httpRequestPattern = httpRequestPattern,
                            httpResponsePattern = httpResponsePattern,
                            ignoreFailure = ignoreFailure,
                            examples = rowsToExamples(rowsToBeUsed),
                            sourceProvider = sourceProvider,
                            sourceRepository = sourceRepository,
                            sourceRepositoryBranch = sourceRepositoryBranch,
                            specification = specificationPath,
                            protocol = protocol,
                            specType = SpecType.OPENAPI,
                            operationMetadata = operationMetadata,
                            sourceLocations = sourceLocations,
                            operationSourcePointer = "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}",
                            undeclaredRequestVariantMetadata = undeclaredRequestVariantMetadata
                        )
                    }

                    val requestExamples = mergeRequestExamples(httpRequestPatterns)

                    val requestsForResponseExamplesWithoutNamedRequests =
                        if (canContainNamedRequestExample) emptyList()
                        else requestsForOperationWithoutNamedRequestExamples(httpRequestPatterns)

                    val examples = collateExamplesForExpectations(
                        requestExamples = requestExamples,
                        responseExamplesList = httpResponsePatterns,
                        operationPointer = "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}",
                        requestsForResponseExamplesWithoutNamedRequests = requestsForResponseExamplesWithoutNamedRequests,
                        firstAvailable2xxResponseExample = firstAvailable2xxResponseExample,
                    )

                    val requestExampleNames = requestExamples.keys.toSet()

                    val usedExamples = examples.map { it.name }.toSet()

                    val unusedRequestExampleNames = requestExampleNames - usedExamples

                    val responseThatReturnsNoValues = httpResponsePatterns.find { responsePatternData ->
                        responsePatternData.responsePattern.body == NoBodyPattern
                                && responsePatternData.responsePattern.status == firstNoBodyResponseStatus
                    }

                    val noBodyResponseUpdate = when {
                        responseThatReturnsNoValues != null && unusedRequestExampleNames.isNotEmpty() ->
                            getUpdatedScenarioInfosWithNoBodyResponseExamples(
                                responseThatReturnsNoValues,
                                requestExamples,
                                unusedRequestExampleNames,
                                scenarioInfos,
                                parameters,
                                firstNoBodyResponseStatus,
                                "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}",
                            )

                        else -> NoBodyExampleUpdate(additionalInlineExamples = emptyList(), updatedScenarioInfos = scenarioInfos)
                    }

                    ParsedOperation(
                        scenarioInfos = noBodyResponseUpdate.updatedScenarioInfos,
                        inlineExamples = examples + noBodyResponseUpdate.additionalInlineExamples,
                        unusedRequestExampleNames = requestExampleNames - (examples + noBodyResponseUpdate.additionalInlineExamples).map { it.name }.toSet()
                    )
                }
            }

        if (specmaticConfig.getIgnoreInlineExampleWarnings().not()) {
            data.flatMap { it.unusedRequestExampleNames }.forEach { unusedRequestExampleName ->
                // TODO: Collect as warning
                logger.log(missingResponseExampleErrorMessageForTest(unusedRequestExampleName))
            }
        }


        val scenarioInfos = data.flatMap { it.scenarioInfos }
        val examples = data.flatMap { it.inlineExamples }

        logger.boundary()
        return scenarioInfos to examples
    }

    private fun allPathPatternsGroupedByMethod(collectorContext: CollectorContext): Map<String, List<HttpPathPattern>> {
        return openApiPaths().flatMap { (openApiPath, pathItem) ->
            val pathContext = collectorContext.at(openApiPath)
            openApiOperations(pathItem).map { (httpMethod, openApiOperation) ->
                val methodContext = pathContext.at(httpMethod.lowercase())
                val parameters = (pathItem.parameters.orEmpty() + openApiOperation.parameters.orEmpty()).distinctByNameAndLocation(methodContext)
                httpMethod to toSpecmaticPathParam(openApiPath = openApiPath, parameters = parameters, collectorContext = methodContext)
            }
        }.groupBy({ it.first }, { it.second })
    }

    private fun List<Parameter>.distinctByNameAndLocation(collectorContext: CollectorContext): List<Parameter> {
        val parameterContext = collectorContext.at("parameters")
        return mapIndexed { index, parameter ->
            keyForParameter(parameter, index, parameterContext) to parameter
        }.foldRight(emptySet<String>() to emptyList<Parameter>()) { (key, parameter), (seen, kept) ->
            if (key in seen) return@foldRight seen to kept
            seen.plus(key) to listOf(parameter).plus(kept)
        }.second
    }

    private fun keyForParameter(parameter: Parameter, index: Int, parameterContext: CollectorContext): String {
        val (resolved, _) = resolveParameter(parameter, parameterContext.at(index))
        return when {
            resolved.name != null && resolved.`in` != null -> "name:${resolved.name}|in:${resolved.`in`}"
            parameter.`$ref` != null -> "ref:${parameter.`$ref`}"
            else -> "index:$index"
        }
    }

    private fun getUpdatedScenarioInfosWithNoBodyResponseExamples(
        responseThatReturnsNoValues: ResponsePatternData,
        requestExamples: Map<String, List<RequestExample>>,
        unusedRequestExampleNames: Set<String>,
        scenarioInfos: List<ScenarioInfo>,
        parameters: List<Parameter>,
        firstNoBodyResponseStatus: Int?,
        operationPointer: String,
    ): NoBodyExampleUpdate {
        val emptyResponse = HttpResponse(
            status = responseThatReturnsNoValues.responsePattern.status,
            headers = emptyMap(),
            body = NoBodyValue
        )
        val examplesOfResponseThatReturnsNoValues: List<NamedStub> =
            requestExamples
                .filterKeys { it in unusedRequestExampleNames }
                .flatMap { (exampleName, examples) ->
                    examples.map { requestExample ->
                        NamedStub(
                            name = exampleName,
                            stub = ScenarioStub(request = requestExample.request, response = emptyResponse, exampleType = ExampleType.INLINE),
                            source = NamedStubSource(
                                operationPointer = operationPointer,
                                requestVariantPointer = requestExample.sourcePointer,
                                responseVariantPointer = responseThatReturnsNoValues.sourcePointer,
                            ),
                        )
                    }
                }

        val updatedScenarioInfos = scenarioInfos.map { scenarioInfo ->
            if (scenarioInfo.httpResponsePattern.body == NoBodyPattern
                && scenarioInfo.httpResponsePattern.status == firstNoBodyResponseStatus
            ) {
                val unusedRequestExample =
                    requestExamples.filter { it.key in unusedRequestExampleNames }

                val rows = getRowsFromRequestExample(unusedRequestExample, parameters, scenarioInfo)

                val updatedExamples: List<Examples> = listOf(
                    Examples(
                        rows.first().columnNames,
                        scenarioInfo.examples.firstOrNull()?.rows.orEmpty() + rows
                    )
                )
                scenarioInfo.copy(
                    examples = updatedExamples
                )
            } else
                scenarioInfo
        }

        return NoBodyExampleUpdate(
            additionalInlineExamples = examplesOfResponseThatReturnsNoValues,
            updatedScenarioInfos = updatedScenarioInfos
        )
    }

    private fun getRowsFromRequestExample(
        requestExample: Map<String, List<RequestExample>>,
        parameters: List<Parameter>,
        scenarioInfo: ScenarioInfo
    ): List<Row> {
        return requestExample.flatMap { (key, requests) ->
            requests.map { requestExample ->
                val request = requestExample.request
                val paramExamples = (request.headers + request.queryParams.asMap()).toList()
                val pathParameterExamples = try {
                    serializedParameterExamples(
                        parameters,
                        key,
                        scenarioInfo.httpRequestPattern.nestedObjectQueryParamsByName(),
                        scenarioInfo.httpRequestPattern.httpQueryParamPattern.queryPatterns,
                        CollectorContext()
                    ).mapValues { it.value.toOpenApiExampleString() }
                } catch (_: Exception) {
                    emptyMap()
                }.entries.map { it.key to it.value }


                val allExamples = buildMap {
                    if (scenarioInfo.httpRequestPattern.body !is NoBodyPattern) {
                        put("(REQUEST-BODY)", request.body.toStringLiteral())
                    }

                    putAll(paramExamples.toMap())
                    putAll(pathParameterExamples.toMap())
                }

                Row(
                    name = key,
                    columnNames = allExamples.keys.toList(),
                    values = allExamples.values.toList(),
                )
            }
        }
    }

    private fun collateExamplesForExpectations(
        operationPointer: String,
        requestExamples: Map<String, List<RequestExample>>,
        responseExamplesList: List<ResponsePatternData>,
        requestsForResponseExamplesWithoutNamedRequests: List<RequestExample>,
        firstAvailable2xxResponseExample: ResponseExampleIdentifier?,
    ): List<NamedStub> {
        return responseExamplesList.flatMap { responseData ->
            responseData.examples.filterNot { (_, response) ->
                response.status == HttpStatusCode.MethodNotAllowed.value ||
                        response.status == HttpStatusCode.UnsupportedMediaType.value
            }.flatMap { (name, response) ->
                val requests = requestExamples[name]
                    ?: requestsForResponseExamplesWithoutNamedRequests.takeIf {
                        firstAvailable2xxResponseExample?.matches(response, name) == true
                    }
                    ?: emptyList()

                requests.map { requestExample ->
                    NamedStub(
                        name = name,
                        stub = ScenarioStub(request = requestExample.request, response = response, exampleType = ExampleType.INLINE),
                        source = NamedStubSource(
                            operationPointer = operationPointer,
                            requestVariantPointer = requestExample.sourcePointer,
                            responseVariantPointer = responseData.sourcePointer,
                        ),
                    )
                }
            }
        }
    }

    private fun requestsForOperationWithoutNamedRequestExamples(
        requestPatterns: List<RequestPatternsData>
    ): List<RequestExample> =
        requestPatterns.flatMap { requestPatternData ->
            val requestPattern = requestPatternData.requestPattern
            val request = HttpRequest(
                method = requestPattern.method,
                path = requestPattern.httpPathPattern?.toInternalPath()
            )

            requestPattern.securitySchemes.map { securityScheme ->
                RequestExample(
                    request = securityScheme.addTo(request),
                    sourcePointer = requestPatternData.sourcePointer,
                )
            }
        }.distinct()

    private fun mergeRequestExamples(requestPatterns: List<RequestPatternsData>): Map<String, List<RequestExample>> {
        return requestPatterns
            .flatMap { requestPattern ->
                requestPattern.examples.map { (name, requests) ->
                    name to requests.map { request ->
                        RequestExample(request = request, sourcePointer = requestPattern.sourcePointer)
                    }
                }
            }
            .groupBy(keySelector = { it.first }, valueTransform = { it.second })
            .mapValues { (_, groupedRequests) -> groupedRequests.flatten() }
    }

    private fun scenarioName(
        operation: Operation,
        response: ApiResponse,
        httpRequestPattern: HttpRequestPattern
    ): String = operation.summary?.let {
        """${operation.summary}. Response: ${response.description}"""
    } ?: "${httpRequestPattern.testDescription()}. Response: ${response.description}"

    private fun isAcceptHeaderCompatibleWithResponsePattern(
        requestPattern: HttpRequestPattern,
        responsePattern: HttpResponsePattern
    ): Boolean {
        val responseContentType = responsePattern.headersPattern.contentType ?: return true
        val acceptHeaderPattern = requestPattern.headersPattern.pattern.getCaseInsensitive(ACCEPT)?.value ?: return true

        val knownAcceptValues = knownAcceptValues(acceptHeaderPattern) ?: return true
        if (knownAcceptValues.isEmpty()) return true

        return knownAcceptValues.any { acceptValue ->
            isResponseContentTypeAccepted(acceptValue, responseContentType)
        }
    }

    private fun warnIfAcceptHeaderDoesNotAllowResponseContentType(
        requestPattern: HttpRequestPattern,
        responsePattern: HttpResponsePattern,
        collectorContext: CollectorContext
    ) {
        if (isAcceptHeaderCompatibleWithResponsePattern(requestPattern, responsePattern)) return

        val acceptHeaderPattern = requestPattern.headersPattern.pattern.getCaseInsensitive(ACCEPT)?.value ?: return
        val knownAcceptValues = knownAcceptValues(acceptHeaderPattern) ?: return
        val responseContentType = responsePattern.headersPattern.contentType ?: return

        collectorContext.record(
            message = "Accept header values ${knownAcceptValues.joinToString(", ")} do not allow response Content-Type \"$responseContentType\"",
            isWarning = true,
            ruleViolation = OpenApiLintViolations.MEDIA_TYPE_OVERRIDDEN
        )
    }

    private fun recordMethodNotAllowedResponseWithoutDisallowedMethod(
        collectorContext: CollectorContext,
        httpMethod: String,
        openApiPath: String,
        methodsForPath: Set<String>,
        responsePatternData: ResponsePatternData
    ) {
        if (responsePatternData.responsePattern.status != HttpStatusCode.MethodNotAllowed.value) return
        if (methodsForPath.firstMethodNotDeclaredForPath() != null) return

        collectorContext.at("responses").at(HttpStatusCode.MethodNotAllowed.value.toString()).record(
            message = "405 response for $httpMethod $openApiPath may never occur because all known HTTP methods are already declared for $openApiPath.",
            isWarning = true,
            ruleViolation = OpenApiLintViolations.METHOD_NOT_ALLOWED_RESPONSE_HAS_NO_DISALLOWED_METHOD
        )
    }

    private fun knownAcceptValues(acceptHeaderPattern: Pattern): Set<String>? {
        val resolvedPattern = resolvedHop(acceptHeaderPattern, Resolver(newPatterns = patterns))

        return when (resolvedPattern) {
            is ExactValuePattern -> {
                val value = (resolvedPattern.pattern as? StringValue)?.toStringLiteral() ?: return null
                setOf(value)
            }

            is EnumPattern -> {
                val values = resolvedPattern.pattern.pattern.mapNotNull {
                    (it as? ExactValuePattern)?.pattern as? StringValue
                }.map { it.toStringLiteral() }

                if (values.size == resolvedPattern.pattern.pattern.size) values.toSet() else null
            }

            is AnyPattern -> {
                val values = resolvedPattern.pattern.mapNotNull {
                    (it as? ExactValuePattern)?.pattern as? StringValue
                }.map { it.toStringLiteral() }

                if (values.size == resolvedPattern.pattern.size) values.toSet() else null
            }

            else -> null
        }
    }

    private fun rowsToExamples(specmaticExampleRows: List<Row>): List<Examples> =
        when (specmaticExampleRows) {
            emptyList<Row>() -> emptyList()
            else -> {
                val examples = Examples(
                    specmaticExampleRows.first().columnNames,
                    specmaticExampleRows
                )

                listOf(examples)
            }
        }

    private fun testRowsFromExamples(
        responseExamples: Map<String, HttpResponse>,
        requestExampleAsHttpRequests: Map<String, List<HttpRequest>>,
        operation: Operation,
        parameters: List<Parameter>,
        openApiRequest: Pair<String, MediaType>?,
        first2xxResponseStatus: Int?,
        firstAvailable2xxResponseExample: ResponseExampleIdentifier?,
        canContainNamedRequestExample: Boolean,
        httpMethod: String,
        openApiPath: String,
        nestedObjectQueryParamsByName: Map<String, NestedObjectQueryParam> = emptyMap(),
        effectiveQueryPatterns: Map<String, Pattern> = emptyMap()
    ): List<Row> {

        return responseExamples.mapNotNull { (exampleName, responseExample) ->
            if (responseExample.status == HttpStatusCode.MethodNotAllowed.value || responseExample.status == HttpStatusCode.UnsupportedMediaType.value) {
                return@mapNotNull null
            }

            val parameterExamples: Map<String, Any> = serializedParameterExamples(parameters, exampleName, nestedObjectQueryParamsByName, effectiveQueryPatterns, CollectorContext())

            val requestBodyExample: Map<String, Any> =
                requestBodyExample(openApiRequest, exampleName, operation.summary)

            val requestExamples = parameterExamples.plus(requestBodyExample).map { (key, value) ->
                if (value.toOpenApiExampleString().contains("externalValue")) "${key}_filename" to value
                else key to value
            }.toMap().ifEmpty { mapOf(SPECMATIC_TEST_WITH_NO_REQ_EX to "") }

            if (requestExamples.containsKey(SPECMATIC_TEST_WITH_NO_REQ_EX)) {
                if (strictMode && canContainNamedRequestExample) {
                    throw ContractException(missingRequestExampleErrorMessage(exampleName))
                }
                val shouldUseResponseExample = if (canContainNamedRequestExample)
                    responseExample.status == first2xxResponseStatus
                else
                    firstAvailable2xxResponseExample?.matches(responseExample, exampleName) == true

                if (shouldUseResponseExample.not()) {
                    // TODO: Collect as warning
                    if (specmaticConfig.getIgnoreInlineExampleWarnings().not()) {
                        val warning = when {
                            canContainNamedRequestExample -> missingRequestExampleErrorMessageForTest(exampleName)
                            responseExample.status in 200..299 && firstAvailable2xxResponseExample != null ->
                                unselected2xxResponseExampleWarning(
                                    exampleName,
                                    responseExample.status,
                                    httpMethod,
                                    openApiPath,
                                    firstAvailable2xxResponseExample.name,
                                    firstAvailable2xxResponseExample.status
                                )
                            else -> responseExampleWithoutRequestWarning(
                                exampleName,
                                responseExample.status,
                                httpMethod,
                                openApiPath
                            )
                        }
                        logger.log(warning)
                    }
                    return@mapNotNull null
                }
            }

            Row(
                requestExamples.keys.toList().map { keyName: String -> keyName },
                requestExamples.values.toList().map { value: Any? -> value.toOpenApiExampleString() }
                    .map { valueString: String ->
                        if (valueString.contains("externalValue")) {
                            ObjectMapper().readValue(valueString, Map::class.java).values.first().toOpenApiExampleString()
                        } else valueString
                    },
                name = exampleName,
                requestExample = requestExampleAsHttpRequests[exampleName]?.first(),
                responseExample = responseExample
            )
        }
    }

    data class OperationIdentifier(val requestMethod: String, val requestPath: String, val responseStatus: Int, val requestContentType: String?, val responseContentType: String?) {
        constructor(scenarioStub: ScenarioStub) : this (
            requestMethod = scenarioStub
                .requestElsePartialRequest()
                .method
                .orEmpty(),
            requestPath = scenarioStub
                .requestElsePartialRequest()
                .path
                ?.let { path -> runCatching { URI(path).path.orEmpty() }.getOrDefault(path) }
                .orEmpty(),
            responseStatus = scenarioStub
                .responseElsePartialResponse()
                .status,
            requestContentType = scenarioStub
                .requestElsePartialRequest()
                .contentType()
                ?.split(";")
                ?.firstOrNull(),
            responseContentType = scenarioStub
                .responseElsePartialResponse()
                .contentType()
                ?.split(";")
                ?.firstOrNull()
        )
    }

    private fun requestBodyExample(
        openApiRequest: Pair<String, MediaType>?,
        exampleName: String,
        operationSummary: String?
    ): Map<String, Any> {
        if(openApiRequest == null)
            return emptyMap()

        val (requestBodyContentType, requestBodyMediaType) = openApiRequest

        val requestExampleValue: Any? =
            resolveExample(requestBodyMediaType.examples?.get(exampleName))?.value

        val requestBodyExample: Map<String, Any> = if (requestExampleValue != null) {
            if (requestBodyContentType == "application/x-www-form-urlencoded" || requestBodyContentType == "multipart/form-data") {
                formFieldsFromExampleValue(requestExampleValue, exampleName, operationSummary)
            } else {
                mapOf("(REQUEST-BODY)" to requestExampleValue)
            }
        } else {
            emptyMap()
        }
        return requestBodyExample
    }

    private fun formFieldExamplesFromMediaType(
        requestBodyMediaType: MediaType,
        operationSummary: String?
    ): Map<String, Map<String, String>> {
        return requestBodyMediaType.examples.orEmpty().mapNotNull { (exampleName, example) ->
            val requestExampleValue = resolveExample(example)?.value ?: return@mapNotNull null

            exampleName to formFieldsFromExampleValue(requestExampleValue, exampleName, operationSummary)
        }.toMap()
    }

    private fun multiPartFormDataExamplesFromMediaType(requestBodyMediaType: MediaType, parts: List<MultiPartFormDataPattern>, operationSummary: String?): Map<String, List<MultiPartContentValue>> {
        return requestBodyMediaType.examples.orEmpty().mapNotNull { (exampleName, example) ->
            val requestExampleValue = resolveExample(example)?.value ?: return@mapNotNull null
            val operationSummaryClause = operationSummary?.let { " for operation \"$it\"" } ?: ""
            val jsonExample = attempt("Could not parse example $exampleName$operationSummaryClause") {
                parsedJSON(requestExampleValue.toOpenApiExampleString()) as JSONObjectValue
            }

            exampleName to jsonExample.jsonObject.map { (partName, partValue) ->
                val partPattern = parts.firstOrNull { withoutOptionality(it.name) == partName }
                multipartContentValue(partName, partValue, partPattern)
            }
        }.toMap()
    }

    private fun multipartContentValue(partName: String, partValue: Value, partPattern: MultiPartFormDataPattern?): MultiPartContentValue {
        val externalValue = (partValue as? JSONObjectValue)?.jsonObject?.get("externalValue")?.toStringLiteral()
        return if (externalValue != null) {
            MultiPartContentValue(
                name = partName,
                filename = externalValue,
                contentType = partPattern?.contentType,
                contentEncoding = partPattern?.contentEncoding,
            )
        } else {
            MultiPartContentValue(
                name = partName,
                contentEncoding = partPattern?.contentEncoding,
                specifiedContentType = partPattern?.contentType,
                content = partPattern?.let { parseMultipartPartContent(it.content, partValue) } ?: partValue,
            )
        }
    }

    private fun parseMultipartPartContent(pattern: Pattern, value: Value): Value {
        return runCatching {
            pattern.parse(value.toStringLiteral(), Resolver())
        }.getOrDefault(value)
    }

    private fun formFieldsFromExampleValue(
        requestExampleValue: Any,
        exampleName: String,
        operationSummary: String?
    ): Map<String, String> {
        val operationSummaryClause = operationSummary?.let { " for operation \"${operationSummary}\"" } ?: ""
        val jsonExample =
            attempt("Could not parse example $exampleName$operationSummaryClause") {
                // TODO: Collect as error
                parsedJSON(requestExampleValue.toOpenApiExampleString()) as JSONObjectValue
            }

        return jsonExample.jsonObject.mapValues { (_, value) ->
            value.toStringLiteral()
        }
    }

    private fun resolveExample(example: Example?): Example? {
        // TODO: Collect as error
        return example?.`$ref`?.let {
            val exampleName = it.substringAfterLast("/")
            parsedOpenApi.components?.examples?.get(exampleName)
        } ?: example
    }

    private fun serializedParameterExamples(
        parameters: List<Parameter>,
        exampleName: String,
        nestedObjectQueryParamsByName: Map<String, NestedObjectQueryParam> = emptyMap(),
        effectiveQueryPatterns: Map<String, Pattern>,
        collectorContext: CollectorContext
    ): Map<String, Any> {
        return parameters.safeFilter<Parameter>(collectorContext).filter { parameterWithContext ->
            val parameter = parameterWithContext.parameter
            parameter.examples.orEmpty().any { it.key == exampleName }
        }.flatMap { parameterWithContext ->
            val parameter = parameterWithContext.parameter
            // TODO: Collect as error
            val exampleValue: Example = parameter.examples[exampleName] ?: throw ContractException("The value of ${parameter.name} in example $exampleName was unexpectedly found to be null.")
            serializedParameterExample(
                parameter = parameter,
                exampleValue = resolveExample(exampleValue)?.value ?: "",
                nestedObjectQueryParamsByName = nestedObjectQueryParamsByName,
                effectiveQueryPatterns = effectiveQueryPatterns,
                exampleContext = parameterWithContext.collectorContext.at("examples").at(exampleName).at("value")
            ).entries
        }.associate { it.key to it.value }
    }

    private fun openApiPaths() = parsedOpenApi.paths.orEmpty()

    private fun openApiSchemas() = parsedOpenApi.components?.schemas.orEmpty()

    private fun isNumber(value: String): Boolean {
        return value.toIntOrNull() != null
    }

    private fun String.toSpecmaticResponseStatus(): Int {
        return if (this == "default") DEFAULT_RESPONSE_CODE else toInt()
    }

    private fun toHttpResponsePatterns(responses: ApiResponses?, collectorContext: CollectorContext, openApiPath: String, httpMethod: String): List<ResponsePatternData> {
        val responsesContext = collectorContext.at("responses")
        val explicitlyDefinedStatuses = responses.orEmpty().keys.mapNotNull { it.toIntOrNull() }.toSet()

        return responses.orEmpty().map { (status, response) ->
            logger.debug("Processing response payload with status $status")
            val statusContext = responsesContext.at(status)
            val (resolvedResponse, responseContext) = resolveResponse(response, statusContext)
            val responseUseSitePointer = "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}/responses/$status"
            val responseBasePointer = sourcePointerForRefUseSite(responseUseSitePointer, response.`$ref`)
            val headersMap = openAPIHeadersToSpecmatic(resolvedResponse, responseContext)
            val finalizedStatus = statusContext.check<String>(value = status, isValid = { isNumber(status) || status == "default" })
                .violation { OpenApiLintViolations.INVALID_OPERATION_STATUS }
                .message { "Expected status codes to be numbers or default, but \"$status\" was found" }
                .orUse("Treating this response as the OpenAPI \"default\" status code.") { "default" }
                .build()

            val responseHeaderPointers = buildResponseHeaderPointers(resolvedResponse, responseBasePointer)

            attempt(breadCrumb = status) {
                openAPIResponseToSpecmatic(
                    response = resolvedResponse,
                    status = finalizedStatus,
                    headersMap = headersMap,
                    collectorContext = responseContext,
                    responseBasePointer = responseBasePointer,
                    responseUseSitePointer = responseUseSitePointer,
                    responseHeaderPointers = responseHeaderPointers,
                    explicitlyDefinedStatuses = explicitlyDefinedStatuses,
                )
            }
        }.flatten()
    }

    private fun buildResponseHeaderPointers(response: ApiResponse, responseBasePointer: String): Map<String, String> {
        return response.headers.orEmpty().mapValues { (headerName, header) ->
            val headerUseSitePointer = "$responseBasePointer/headers/${escapeJsonPointer(headerName)}"
            sourcePointerForRefUseSite(headerUseSitePointer, header.`$ref`)
        }
    }

    private fun openAPIHeadersToSpecmatic(response: ApiResponse, collectorContext: CollectorContext): Map<String, Pair<Pattern, CollectorContext>> {
        val headersContext = collectorContext.at("headers")
        return response.headers.orEmpty().map { (headerName, header) ->
            logger.debug("Processing response header $headerName")
            val parameterInternalName = toSpecmaticParamName(header.required != true, headerName)
            val (resolvedHeader, context) = resolveResponseHeader(header, headersContext.at(headerName))
            val headerToProcess = context.requirePojo(
                message = { "No schema defined" },
                fallbackHint = "Accepting any value for this header.",
                ruleViolation = { OpenApiLintViolations.MISSING_SCHEMA },
                extract = { resolvedHeader.schema },
                createDefault = { Schema<Any>() }
            )
            parameterInternalName to Pair(
                first = toSpecmaticPattern(schema = headerToProcess, typeStack = emptyList(), collectorContext = context.at("schema")),
                second = context
            )
        }.toMap()
    }

    data class ResponsePatternData(
        val response: ApiResponse,
        val mediaType: MediaType,
        val responsePattern: HttpResponsePattern,
        val examples: Map<String, HttpResponse>,
        val sourcePointer: String,
    )

    private fun resolveResponseHeader(header: Header, collectorContext: CollectorContext): Pair<Header, CollectorContext> {
        if (header.`$ref` == null) return Pair(header, collectorContext)
        val headerComponentName = header.`$ref`.substringAfterLast("/")
        val hasReusableHeader = parsedOpenApi.components?.headers?.contains(headerComponentName) == true
        return Pair(
            first = collectorContext.at($$"$ref").requirePojo(
                message = { "Header reference '${header.`$ref`}' could not be resolved" },
                fallbackHint = "Accepting any value for this header.",
                extract = { parsedOpenApi.components?.headers?.get(headerComponentName) },
                ruleViolation = { OpenApiLintViolations.UNRESOLVED_REFERENCE },
                createDefault = { Header().apply { schema = Schema<Any>(); required = false } },
            ),
            second = if (hasReusableHeader) {
                collectorContext.withPath("components").at("headers").at(headerComponentName)
            } else {
                collectorContext
            }
        )
    }

    private fun resolveResponse(response: ApiResponse, collectorContext: CollectorContext): Pair<ApiResponse, CollectorContext> {
        if (response.`$ref` == null) return Pair(response, collectorContext)
        val responseComponentName = response.`$ref`.substringAfterLast("/")
        val hasReusableResponse = parsedOpenApi.components?.responses?.contains(responseComponentName) == true
        return Pair(
            first = collectorContext.at($$"$ref").requirePojo(
                message = { "Response reference '${response.`$ref`}' could not be resolved" },
                fallbackHint = "Treating the response as having no body or headers.",
                extract = { parsedOpenApi.components?.responses?.get(responseComponentName) },
                ruleViolation = { OpenApiLintViolations.UNRESOLVED_REFERENCE },
                createDefault = { ApiResponse() }
            ),
            second = if (hasReusableResponse) {
                collectorContext.withPath("components").at("responses").at(responseComponentName)
            } else {
                collectorContext
            }
        )
    }

    private fun openAPIResponseToSpecmatic(
        response: ApiResponse,
        status: String,
        headersMap: Map<String, Pair<Pattern, CollectorContext>>,
        collectorContext: CollectorContext,
        responseBasePointer: String,
        responseUseSitePointer: String,
        explicitlyDefinedStatuses: Set<Int>,
        responseHeaderPointers: Map<String, String> = emptyMap(),
    ): List<ResponsePatternData> {
        val headerExamples =
            if (specmaticConfig.getIgnoreInlineExamples())
                emptyMap()
            else
                response.headers.orEmpty().entries.fold(emptyMap<String, Map<String, String>>()) { acc, (headerName, header) ->
                    extractParameterExamples(header.examples, headerName, acc)
                }

        if (response.content == null || response.content.isEmpty()) {
            val responsePattern =
                HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(
                        headersMap.mapValues { it.value.first },
                        preferEscapedSoapAction = preferEscapedSoapAction,
                        parameterPointers = responseHeaderPointers
                    ),
                    body = NoBodyPattern,
                    status = status.toSpecmaticResponseStatus(),
                    explicitlyDefinedStatuses = explicitlyDefinedStatuses,
                )

            val examples =
                headerExamples.mapNotNull { (exampleName, headerExamples) ->
                    val intStatus = status.toIntOrNull()?.takeIf { it != 0 } ?: return@mapNotNull null

                    exampleName to
                        HttpResponse(
                            intStatus,
                            body = NoBodyValue,
                            headers = headerExamples,
                        )
                }.toMap()

            return listOf(
                ResponsePatternData(
                    response = response,
                    examples = examples,
                    mediaType = MediaType(),
                    responsePattern = responsePattern,
                    sourcePointer = responseUseSitePointer,
                )
            )
        }

        val contentTypeHeader = headersMap.entries.find { it.key.lowercase() in listOf("content-type", "content-type?") }?.value
        val contentContext = collectorContext.at("content")
        return response.content.map { (contentType, mediaType) ->
            logger.debug("Processing response with content type $contentType")
            val mediaTypeContext = contentContext.at(contentType)
            val actualContentType = if (contentTypeHeader != null) {
                val (pattern, context) = contentTypeHeader
                getAndLogActualContentTypeHeader(pattern, contentType, context) ?: contentType
            } else {
                contentType
            }

            val responsePattern = HttpResponsePattern(
                headersPattern = HttpHeadersPattern(
                    headersMap.mapValues { it.value.first },
                    contentType = contentType,
                    preferEscapedSoapAction = preferEscapedSoapAction,
                    parameterPointers = responseHeaderPointers
                ),
                status = status.toSpecmaticResponseStatus(),
                explicitlyDefinedStatuses = explicitlyDefinedStatuses,
                body = when (contentType) {
                    "application/xml" -> {
                        val rawXmlBody = toXMLPattern(mediaType, mediaTypeContext)
                        val xmlSchemaPointer = "$responseBasePointer/content/${escapeJsonPointer(contentType)}/schema"
                        annotateWithPropertyPointers(rawXmlBody, mediaType.schema, xmlSchemaPointer)
                    }
                    else -> {
                        val rawBody = toSpecmaticPattern(
                            mediaType = mediaType,
                            contentType = contentType,
                            collectorContext = mediaTypeContext,
                        )
                        val schemaPointer = "$responseBasePointer/content/${escapeJsonPointer(contentType)}/schema"
                        annotateWithPropertyPointers(rawBody, mediaType.schema, schemaPointer)
                    }
                }
            )

            val exampleBodies: Map<String, String?> =
                if (specmaticConfig.getIgnoreInlineExamples())
                    emptyMap()
                else
                    mediaType.examples?.mapValues {
                        resolveExample(it.value)?.value.toOpenApiExampleString()
                    } ?: emptyMap()

            val examples: Map<String, HttpResponse> =
                when (status.toIntOrNull()) {
                    0, null -> emptyMap()
                    else -> exampleBodies.map {
                        val mappedHeaderExamples = headerExamples[it.key]?.let { headerExample ->
                            if(headerExample.entries.find { contentType -> contentType.key.lowercase() == "content-type" } == null)
                                headerExample.plus(CONTENT_TYPE to actualContentType)
                            else
                                headerExample
                        } ?: mapOf(CONTENT_TYPE to actualContentType)

                        it.key to HttpResponse(
                            status.toInt(),
                            body = it.value ?: "",
                            headers = mappedHeaderExamples
                        )
                    }.toMap()
                }

            ResponsePatternData(
                response = response,
                examples = examples,
                mediaType = mediaType,
                responsePattern = responsePattern,
                sourcePointer = "$responseUseSitePointer/content/${escapeJsonPointer(contentType)}",
            )
        }
    }

    private fun parseOperationSecuritySchemas(operation: Operation, securitySchemeComponents: Map<String, OpenAPISecurityScheme>, collectorContext: CollectorContext): List<OpenAPISecurityScheme> {
        logger.debug("Associating security schemes")
        val (securitySchemes, baseCollectorContext) = if (operation.security != null) {
            operation.security to collectorContext.at("security")
        } else {
            parsedOpenApi.security to collectorContext.withPath("security")
        }

        if (securitySchemes.isNullOrEmpty()) return listOf(NoSecurityScheme())
        fun getSecurityScheme(name: String, requiredScopes: List<String>, collectorContext: CollectorContext): OpenAPISecurityScheme? {
            return collectorContext.checkOptional<OpenAPISecurityScheme?>(name = name, value = securitySchemeComponents[name], isValid = { it != null })
                .violation { OpenApiLintViolations.SECURITY_SCHEME_MISSING }
                .message { "Didn't find Security schema with name $name" }
                .orUse("Ignoring security scheme $name.") { null }
                .build()
                ?.withRequiredScopes(requiredScopes)
        }

        return securitySchemes.withIndex().mapNotNull { (index, securityScheme) ->
            val indexedCollectorContext = baseCollectorContext.at(index)
            when (securityScheme.keys.size) {
                0 -> NoSecurityScheme()
                1 -> {
                    val name = securityScheme.keys.single()
                    getSecurityScheme(name, securityScheme[name].orEmpty(), indexedCollectorContext)
                }
                else -> CompositeSecurityScheme(securityScheme.keys.mapNotNull { name ->
                    getSecurityScheme(name, securityScheme[name].orEmpty(), indexedCollectorContext)
                })
            }
        }
    }

    private fun OpenAPISecurityScheme.withRequiredScopes(scopes: List<String>): OpenAPISecurityScheme {
        if (this !is BearerSecurityScheme) return this
        val updatedAuthentication = when (val authentication = this.authentication) {
            is BearerAuthentication.HttpBearer -> authentication
            is BearerAuthentication.OAuth2 -> authentication.copy(requiredScopes = scopes.toList())
            is BearerAuthentication.OpenIdConnect -> authentication.copy(requiredScopes = scopes.toList())
        }

        return copy(authentication = updatedAuthentication)
    }

    private fun toHttpRequestPatterns(
        httpPathPattern: HttpPathPattern,
        httpQueryParamPattern: HttpQueryParamPattern,
        httpMethod: String,
        operation: Operation,
        parameters: List<Parameter>,
        collectorContext: CollectorContext,
        openApiPath: String,
        requestHeaderPointers: Map<String, String> = emptyMap()
    ): List<RequestPatternsData> {
        logger.debug("Processing requests for $httpMethod")
        val securitySchemeEntries = parsedOpenApi.components?.securitySchemes.orEmpty()
        val securitySchemeComponents = securitySchemeEntries.mapNotNull { (schemeName, scheme) ->
            val schemeContext = collectorContext.withPath("components").at("securitySchemes").at(schemeName)
            toSecurityScheme(schemeName, scheme, schemeContext)?.let { schemeName to it }
        }.toMap()

        val securitySchemesForRequestPattern = parseOperationSecuritySchemas(operation, securitySchemeComponents, collectorContext)

        val headersMap = parameters.safeFilter<HeaderParameter>(collectorContext).associate { parameterWithContext ->
            val parameter = parameterWithContext.parameter
            logger.debug("Processing request header ${parameter.name}")
            val headerParamScope = parameterWithContext.collectorContext
            toSpecmaticParamName(parameter.required != true, parameter.name) to Pair(
                first = toSpecmaticPattern(schema = parameter.schema, typeStack = emptyList(), collectorContext = headerParamScope.at("schema")),
                second = headerParamScope
            )
        }

        val (effectiveHeadersMap, effectiveSecuritySchemes) = resolveSecurityHeaderOverrides(
            headersMap = headersMap,
            securitySchemes = securitySchemesForRequestPattern
        )

        val contentTypeHeader = effectiveHeadersMap.entries.find { it.key.lowercase() in listOf("content-type", "content-type?") }?.value
        val headersPattern = HttpHeadersPattern(
            effectiveHeadersMap.mapValues { it.value.first },
            preferEscapedSoapAction = preferEscapedSoapAction,
            parameterPointers = requestHeaderPointers.mapValues { "${it.value}/name" }
        )
        val requestPattern = HttpRequestPattern(
            httpPathPattern = httpPathPattern,
            httpQueryParamPattern = httpQueryParamPattern,
            method = httpMethod,
            headersPattern = headersPattern,
            securitySchemes = effectiveSecuritySchemes
        )

        val exampleQueryParams = namedQueryExampleParams(
            parameters,
            requestPattern.nestedObjectQueryParamsByName(),
            requestPattern.httpQueryParamPattern.queryPatterns,
            collectorContext
        )
        val examplePathParams = namedExampleParams<PathParameter>(parameters)
        val exampleHeaderParams = namedExampleParams<HeaderParameter>(parameters)

        val exampleRequestBuilder = ExampleRequestBuilder(
            examplePathParams,
            exampleHeaderParams,
            exampleQueryParams,
            httpPathPattern,
            httpMethod,
            effectiveSecuritySchemes
        )

        val (requestBody, requestBodyContext) = resolveRequestBody(operation, collectorContext) ?: return listOf(
            RequestPatternsData(
                requestPattern = requestPattern.copy(body = NoBodyPattern),
                examples = exampleRequestBuilder.examplesBasedOnParameters,
                sourcePointer = "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}"
            )
        )

        if (requestBody.content == null || requestBody.content.isEmpty()) {
            val patternData = RequestPatternsData(
                requestPattern = requestPattern.copy(body = NoBodyPattern),
                examples = exampleRequestBuilder.examplesBasedOnParameters,
                sourcePointer = "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}"
            )

            return listOf(patternData)
        }

        val contentContext = requestBodyContext.at("content")
        return requestBody.content.map { (contentType, mediaType) ->
            logger.debug("Processing request payload with media type $contentType")
            val mediaTypeContext = contentContext.at(contentType)
            when (contentType.lowercase()) {
                "multipart/form-data" -> {
                    val partSchemas = resolveSchemaIfRef(mediaType.schema, collectorContext = mediaTypeContext)
                    val parts: List<MultiPartFormDataPattern> =
                        partSchemas.resolvedSchema.properties.orEmpty().map { (partName, partSchema) ->
                            val partNameContext = partSchemas.collectorContext.at("properties").at(partName)
                            val partContentType = mediaType.encoding?.get(partName)?.contentType
                                ?: partSchema.defaultMultiPartContentType()
                            val partNameWithPresence = if (partSchemas.resolvedSchema.required?.contains(partName) == true)
                                partName
                            else
                                "$partName?"

                            MultiPartContentPattern(
                                name = partNameWithPresence,
                                content = toSpecmaticPattern(partSchema, emptyList(), collectorContext = partNameContext),
                                contentType = partContentType,
                                filename = FilenamePattern.Ignore,
                            )
                        }

                    val allExamples =
                        if (specmaticConfig.getIgnoreInlineExamples())
                            emptyMap()
                        else
                            exampleRequestBuilder.examplesWithMultiPartFormData(
                                contentType = contentType,
                                exampleMultiPartFormData = multiPartFormDataExamplesFromMediaType(mediaType, parts, operation.summary),
                            )

                    val requestBodyUseSitePointer = "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}/requestBody"
                    val requestBodyBasePointer = sourcePointerForRefUseSite(requestBodyUseSitePointer, operation.requestBody?.`$ref`)
                    val schemaPointer = "$requestBodyBasePointer/content/${escapeJsonPointer(contentType)}/schema"
                    Pair(
                        requestPattern.copy(
                            body = NoBodyPattern,
                            multiPartFormDataPattern = parts,
                            multiPartPointers = formContentPointers(mediaType.schema, schemaPointer),
                            headersPattern = headersPatternWithContentType(requestPattern, contentType)
                        ), allExamples
                    )
                }

                "application/x-www-form-urlencoded" -> {
                    val allExamples =
                        if (specmaticConfig.getIgnoreInlineExamples())
                            emptyMap()
                        else
                            exampleRequestBuilder.examplesWithFormFields(
                                formFieldExamplesFromMediaType(mediaType, operation.summary),
                                contentType
                            )

                    val requestBodyUseSitePointer = "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}/requestBody"
                    val requestBodyBasePointer = sourcePointerForRefUseSite(requestBodyUseSitePointer, operation.requestBody?.`$ref`)
                    val schemaPointer = "$requestBodyBasePointer/content/${escapeJsonPointer(contentType)}/schema"
                    Pair(
                        requestPattern.copy(
                            body = NoBodyPattern,
                            formFieldsPattern = toFormFields(mediaType, mediaTypeContext),
                            formFieldPointers = formContentPointers(mediaType.schema, schemaPointer),
                            headersPattern = headersPatternWithContentType(requestPattern, contentType)
                        ), allExamples
                    )
                }

                "application/xml" -> {
                    val examplesFromMediaType = mediaType.examples ?: emptyMap()
                    val exampleBodies: Map<String, String?> = examplesFromMediaType.mapValues {
                        resolveExample(it.value)?.value.toOpenApiExampleString()
                    }

                    val allExamples =
                        if (specmaticConfig.getIgnoreInlineExamples())
                            emptyMap()
                        else
                            exampleRequestBuilder.examplesWithRequestBodies(exampleBodies, contentType)

                    val rawXmlBody = toXMLPattern(mediaType, collectorContext = mediaTypeContext)
                    val requestBodyUseSitePointer = "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}/requestBody"
                    val requestBodyBasePointer = sourcePointerForRefUseSite(requestBodyUseSitePointer, operation.requestBody?.`$ref`)
                    val xmlSchemaPointer = "$requestBodyBasePointer/content/${escapeJsonPointer(contentType)}/schema"
                    val annotatedXmlBody = annotateWithPropertyPointers(rawXmlBody, mediaType.schema, xmlSchemaPointer)
                    Pair(
                        requestPattern.copy(
                            body = annotatedXmlBody,
                            headersPattern = headersPatternWithContentType(requestPattern, contentType)
                        ), allExamples
                    )
                }

                else -> {
                    val actualContentType = if (contentTypeHeader != null) {
                        val (pattern, context) = contentTypeHeader
                        getAndLogActualContentTypeHeader(pattern, contentType, context) ?: contentType
                    } else {
                        contentType
                    }

                    val examplesFromMediaType = mediaType.examples ?: emptyMap()
                    val exampleBodies: Map<String, String?> = examplesFromMediaType.mapValues {
                        resolveExample(it.value)?.value.toOpenApiExampleString()
                    }

                    val allExamples =
                        if (specmaticConfig.getIgnoreInlineExamples())
                            emptyMap()
                        else
                            exampleRequestBuilder.examplesWithRequestBodies(exampleBodies, actualContentType)

                    val bodyIsRequired: Boolean = requestBody.required ?: false

                    val rawBody = toSpecmaticPattern(mediaType, contentType = contentType, collectorContext = mediaTypeContext)
                    val requestBodyUseSitePointer = "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}/requestBody"
                    val requestBodyBasePointer = sourcePointerForRefUseSite(requestBodyUseSitePointer, operation.requestBody?.`$ref`)
                    val schemaPointer = "$requestBodyBasePointer/content/${escapeJsonPointer(contentType)}/schema"
                    val bodyWithPointers = annotateWithPropertyPointers(rawBody, mediaType.schema, schemaPointer)
                    val body = if (bodyIsRequired) bodyWithPointers else OptionalBodyPattern.fromPattern(bodyWithPointers)

                    Pair(
                        requestPattern.copy(
                            body = body,
                            headersPattern = headersPatternWithContentType(requestPattern, contentType)
                        ), allExamples
                    )
                }
            }.let {
                RequestPatternsData(
                    examples = it.second,
                    requestPattern = it.first,
                    original = Pair(contentType, mediaType),
                    sourcePointer = "${pathScopePointer(openApiPath)}/${httpMethod.lowercase()}/requestBody/content/${escapeJsonPointer(contentType)}",
                )
            }
        }
    }

    private fun getAndLogActualContentTypeHeader(contentTypeHeaderPattern: Pattern, contentType: String?, collectorContext: CollectorContext): String? {
        val warning = "Content-Type should not be declared as a header per OAS standards"
        collectorContext.record(warning, isWarning = true, ruleViolation = OpenApiLintViolations.MEDIA_TYPE_OVERRIDDEN)

        val concretePattern = resolvedHop(contentTypeHeaderPattern, Resolver(newPatterns = patterns))
        try {
            val generated1 = concretePattern.generate(Resolver()).toStringLiteral()
            val generated2 = concretePattern.generate(Resolver()).toStringLiteral()
            if (generated1 == generated2 && generated1 != contentType) {
                val warning = "Media type \"$contentType\" does not match the respective Content-Type header. Using the Content-Type header as an override"
                collectorContext.record(warning, isWarning = true, ruleViolation = OpenApiLintViolations.MEDIA_TYPE_OVERRIDDEN)
                return generated1
            }
        } catch (_: ContractException) {
            // if an exception was thrown, we probably can't do the validation
        }

        return contentType
    }

    private fun resolveSecurityHeaderOverrides(
        headersMap: Map<String, Pair<Pattern, CollectorContext>>,
        securitySchemes: List<OpenAPISecurityScheme>
    ): Pair<Map<String, Pair<Pattern, CollectorContext>>, List<OpenAPISecurityScheme>> {
        var effectiveHeaders = headersMap
        var effectiveSecuritySchemes = securitySchemes

        headersMap.forEach { (headerKey, headerValueWithContext) ->
            val headerName = withoutOptionality(headerKey)
            if (securityHeaderNames(effectiveSecuritySchemes).none { it.equals(headerName, ignoreCase = true) }) {
                return@forEach
            }

            val (headerPattern, _) = headerValueWithContext
            when {
                headerPattern.isUnconstrainedStringPattern() -> {
                    effectiveHeaders = effectiveHeaders.minus(headerKey)
                }
                headerPattern.isConstrainedStringOrEnumPattern() -> {
                    effectiveSecuritySchemes = dropSecuritySchemeForHeader(effectiveSecuritySchemes, headerName)
                }
            }
        }

        if (effectiveSecuritySchemes.isEmpty()) {
            effectiveSecuritySchemes = listOf(NoSecurityScheme())
        }

        return Pair(effectiveHeaders, effectiveSecuritySchemes)
    }

    private fun securityHeaderNames(securitySchemes: List<OpenAPISecurityScheme>): List<String> {
        return securitySchemes.flatMap { securityHeaderNames(it) }
    }

    private fun securityHeaderNames(securityScheme: OpenAPISecurityScheme): List<String> {
        return when (securityScheme) {
            is CompositeSecurityScheme -> securityScheme.schemes.flatMap { securityHeaderNames(it) }
            is BearerSecurityScheme, is BasicAuthSecurityScheme -> listOf(AUTHORIZATION)
            is APIKeyInHeaderSecurityScheme -> listOf(securityScheme.name)
            else -> emptyList()
        }
    }

    private fun dropSecuritySchemeForHeader(
        securitySchemes: List<OpenAPISecurityScheme>,
        headerName: String
    ): List<OpenAPISecurityScheme> {
        return securitySchemes.mapNotNull { scheme ->
            when (scheme) {
                is CompositeSecurityScheme -> {
                    val updatedSchemes = dropSecuritySchemeForHeader(scheme.schemes, headerName)
                    when (updatedSchemes.size) {
                        0 -> null
                        1 -> updatedSchemes.single()
                        else -> CompositeSecurityScheme(updatedSchemes)
                    }
                }
                is BearerSecurityScheme, is BasicAuthSecurityScheme ->
                    if (headerName.equals(AUTHORIZATION, ignoreCase = true)) null else scheme
                is APIKeyInHeaderSecurityScheme ->
                    if (scheme.name.equals(headerName, ignoreCase = true)) null else scheme
                else -> scheme
            }
        }
    }

    private fun headersPatternWithContentType(
        requestPattern: HttpRequestPattern,
        contentType: String
    ) = requestPattern.headersPattern.copy(
        contentType = contentType
    )

    private inline fun <reified T : Parameter> namedExampleParams(parameters: List<Parameter>): Map<String, Map<String, String>> {
        if (specmaticConfig.getIgnoreInlineExamples()) return emptyMap()
        return parameters.safeFilter<T>(CollectorContext()).map { it.parameter }.fold(emptyMap()) { acc, parameter ->
            extractParameterExamples(parameter.examples, parameter.name, acc)
        }
    }

    private fun namedQueryExampleParams(
        parameters: List<Parameter>,
        nestedObjectQueryParamsByName: Map<String, NestedObjectQueryParam> = emptyMap(),
        effectiveQueryPatterns: Map<String, Pattern>,
        collectorContext: CollectorContext
    ): Map<String, Map<String, String>> {
        if (specmaticConfig.getIgnoreInlineExamples()) return emptyMap()
        return parameters.safeFilter<QueryParameter>(collectorContext).fold(emptyMap()) { acc, parameterWithContext ->
            extractQueryParameterExamples(
                parameterWithContext.parameter,
                acc,
                nestedObjectQueryParamsByName,
                effectiveQueryPatterns,
                parameterWithContext.collectorContext
            )
        }
    }

    private fun extractParameterExamples(
        examplesToAdd: Map<String, Example>?,
        parameterName: String,
        examplesAccumulatedSoFar: Map<String, Map<String, String>>
    ): Map<String, Map<String, String>> {
        return examplesToAdd.orEmpty()
            .entries.filter { it.value.value.toOpenApiExampleString() !in OMIT }
            .fold(examplesAccumulatedSoFar) { acc, (exampleName, example) ->
                val exampleValue = resolveExample(example)?.value.toOpenApiExampleString()
                val exampleMap = acc[exampleName] ?: emptyMap()
                acc.plus(exampleName to exampleMap.plus(parameterName to exampleValue))
            }
    }

    private fun extractQueryParameterExamples(
        parameter: QueryParameter,
        examplesAccumulatedSoFar: Map<String, Map<String, String>>,
        nestedObjectQueryParamsByName: Map<String, NestedObjectQueryParam> = emptyMap(),
        effectiveQueryPatterns: Map<String, Pattern>,
        parameterContext: CollectorContext
    ): Map<String, Map<String, String>> {
        return parameter.examples.orEmpty()
            .entries.filter { it.value.value.toOpenApiExampleString() !in OMIT }
            .fold(examplesAccumulatedSoFar) { acc, (exampleName, example) ->
                val exampleValue = resolveExample(example)?.value ?: ""
                val exampleMap = acc[exampleName] ?: emptyMap()
                val serializedExamples = serializedQueryParameterExample(
                    parameter = parameter,
                    exampleValue = exampleValue,
                    nestedObjectQueryParamsByName = nestedObjectQueryParamsByName,
                    effectiveQueryPatterns = effectiveQueryPatterns,
                    exampleContext = parameterContext.at("examples").at(exampleName).at("value")
                ).mapValues { it.value.toOpenApiExampleString() }
                acc.plus(exampleName to exampleMap.plus(serializedExamples))
            }
    }

    private fun serializedParameterExample(
        parameter: Parameter,
        exampleValue: Any,
        nestedObjectQueryParamsByName: Map<String, NestedObjectQueryParam> = emptyMap(),
        effectiveQueryPatterns: Map<String, Pattern>,
        exampleContext: CollectorContext
    ): Map<String, Any> {
        return when (parameter) {
            is QueryParameter -> serializedQueryParameterExample(parameter, exampleValue, nestedObjectQueryParamsByName, effectiveQueryPatterns, exampleContext)
            else -> mapOf(parameter.name to exampleValue)
        }
    }

    private fun serializedQueryParameterExample(
        parameter: QueryParameter,
        exampleValue: Any,
        nestedObjectQueryParamsByName: Map<String, NestedObjectQueryParam> = emptyMap(),
        effectiveQueryPatterns: Map<String, Pattern>,
        exampleContext: CollectorContext
    ): Map<String, Any> {
        val schema = parameter.schema ?: return mapOf(parameter.name to exampleValue)
        val (resolvedSchema, _) = resolveSchemaIfRefElseAtSchema(schema, CollectorContext())
        if (!resolvedSchema.isSchema(OBJECT_TYPE) || !parameter.isFormExploded()) return mapOf(parameter.name to exampleValue)

        return objectExampleEntries(exampleValue)
            ?.mapValues { it.value ?: "" }
            ?: nestedObjectQueryStringExampleEntries(
                parameter = parameter,
                exampleValue = exampleValue,
                nestedObjectQueryParam = nestedObjectQueryParamsByName[parameter.name],
                effectivePatterns = effectiveQueryPatterns,
                resolver = Resolver(newPatterns = patterns, mockMode = true),
                exampleContext = exampleContext
            )
            ?: mapOf(parameter.name to exampleValue)
    }

    private fun objectExampleEntries(exampleValue: Any): Map<String, Any?>? {
        return when (exampleValue) {
            is Map<*, *> -> exampleValue.entries.associate { (key, value) -> key.toString() to value }
            is JsonNode -> jsonNodeObjectEntries(exampleValue)
            else -> null
        }
    }

    private fun jsonNodeObjectEntries(exampleValue: JsonNode): Map<String, Any?>? {
        if (!exampleValue.isObject) return null
        return exampleValue.properties().associate { (key, value) -> key to value.toExampleValue() }
    }

    private fun JsonNode.toExampleValue(): Any? {
        return when {
            isNull -> ""
            isTextual -> asText()
            isNumber -> numberValue()
            isBoolean -> booleanValue()
            else -> toString()
        }
    }

    private fun sourceMapFor(file: String): Map<String, YamlNodeLocation> =
        sourceMapCache.getOrPut(file) {
            readExternalFileContent(file)?.let { JsonPointerSourceMap(it).build() }.orEmpty()
        }

    private fun readExternalFileContent(file: String): String? =
        runCatching { File(file).readText() }.getOrNull()
            ?: runCatching { ClasspathHelper.loadFileFromClasspath(file) }.getOrNull()

    private fun resolveExternalFile(refFile: String, currentFile: String): String {
        val resolved = File(currentFile).canonicalFile.parentFile.resolve(refFile)
        if (resolved.exists()) return resolved.canonicalPath
        val parent = File(currentFile).parent ?: "."
        return File(parent, refFile).toPath().normalize().toString().replace(File.separatorChar, '/')
    }

    private data class ExternalRefUse(
        val sourceFile: String,
        val sourcePointer: String,
        val targetFile: String,
        val targetBasePointer: String,
    )

    // BFS over external $refs, starting from the entry file. Populates sourceMapCache with every
    // reachable external file as a by-product, so callers that iterate the cache can simply read
    // this val first to ensure discovery has run.
    private val externalRefUses: List<ExternalRefUse> by lazy {
        val uses = mutableListOf<ExternalRefUse>()
        val queue = ArrayDeque(sourceMapCache.keys.toList())
        val visited = sourceMapCache.keys.toMutableSet()
        while (queue.isNotEmpty()) {
            val file = queue.removeFirst()
            sourceMapFor(file).forEach { (pointer, node) ->
                val rawRef = node.rawRef ?: return@forEach
                val refFile = rawRef.substringBefore("#").takeIf { it.isNotEmpty() }
                // A local $ref inside an external file targets that same file. The parser may rename
                // its target on import (Payload -> Payload_1) to avoid colliding with an entry schema,
                // so it still needs a projection. Entry-local refs are skipped: their schemas are
                // never renamed and are already located via the entry source map.
                val resolved = when {
                    refFile != null -> resolveExternalFile(refFile, file)
                    file != entryFileKey -> file
                    else -> return@forEach
                }
                uses += ExternalRefUse(
                    sourceFile = file,
                    sourcePointer = pointer,
                    targetFile = resolved,
                    targetBasePointer = refFragment(rawRef).orEmpty(),
                )
                if (visited.add(resolved)) queue.addLast(resolved)
            }
        }
        uses
    }

    val externalReferenceFiles: Set<String>
        get() = externalRefUses.asSequence()
            .map { it.targetFile }
            .filter { it != entryFileKey }
            .toSet()

    private fun sourcePointerForRefUseSite(useSitePointer: String, ref: String?): String =
        jsonPointerSourceMap[useSitePointer]?.refTarget
            ?: internalRefTarget(ref)
            ?: internalModelRefPointer(useSitePointer)
            ?: useSitePointer

    private fun internalModelRefPointer(useSitePointer: String): String? {
        val ref = parsedOpenApiModel.at(useSitePointer).path($$"$ref").asText("")
        return internalRefTarget(ref)
    }

    private fun refFragment(ref: String?): String? =
        ref?.substringAfter("#", "")?.ifEmpty { null }

    // A path item can itself be reffed out (paths./x.$ref -> #/components/pathItems/X).
    // The parser inlines it before building the model, so the operation is reachable, but
    // the use-site pointer (/paths/~1x) carries no children in the source map. Resolve it to
    // the component pathItem so request/response/parameter pointers built underneath land on
    // the component definition. The path-item $ref is stripped from the model before parsing,
    // so there is no model-level ref to pass; resolution relies on the source map's refTarget.
    // Non-reffed paths have no refTarget and fall back to the use-site unchanged.
    private fun pathScopePointer(openApiPath: String): String {
        return sourcePointerForRefUseSite("/paths/${escapeJsonPointer(openApiPath)}", ref = null)
    }

    private fun buildParameterPointers(
        openApiPath: String,
        httpMethod: String,
        paramIn: String,
        pathItemParameters: List<Parameter>?,
        operationParameters: List<Parameter>?,
        collectorContext: CollectorContext
    ): Map<String, String> {
        val pathScope = pathScopePointer(openApiPath)
        val pathItemPrefix = "$pathScope/parameters"
        val operationPrefix = "$pathScope/${httpMethod.lowercase()}/parameters"
        val pointers = mutableMapOf<String, String>()

        fun record(parameters: List<Parameter>?, prefix: String) {
            parameters?.forEachIndexed { idx, parameter ->
                val resolved = resolveParameter(parameter, collectorContext.at("parameters").at(idx)).first
                if (resolved.`in` == paramIn && !resolved.name.isNullOrBlank()) {
                    val parameterUseSitePointer = "$prefix/$idx"
                    pointers[resolved.name] = sourcePointerForRefUseSite(parameterUseSitePointer, parameter.`$ref`)
                }
            }
        }

        record(pathItemParameters, pathItemPrefix)
        record(operationParameters, operationPrefix)
        return pointers
    }

    private fun annotateWithPropertyPointers(pattern: Pattern, schema: Schema<*>?, schemaPointer: String): Pattern {
        return when (pattern) {
            is JSONObjectPattern -> annotateJsonObjectPattern(pattern, schema, schemaPointer)
            is ListPattern -> annotateListPattern(pattern, schema, schemaPointer)
            is AnyPattern -> annotateAnyPattern(pattern, schema?.oneOf, schemaPointer)
            is AnyOfPattern -> annotateAnyOfPattern(pattern, schema?.anyOf, schemaPointer)
            is XMLPattern -> annotateXMLPattern(pattern, schema, schemaPointer)
            else -> pattern
        }
    }

    private fun annotateXMLPattern(pattern: XMLPattern, schema: Schema<*>?, schemaPointer: String): XMLPattern {
        if (schema == null) return pattern.copy(schemaPointer = schemaPointer)

        if (schema.`$ref` != null) {
            val targetPointer = sourcePointerForRefUseSite(schemaPointer, schema.`$ref`)
            val (_, resolvedSchema) = resolveReferenceToSchema(schema.`$ref`, CollectorContext())
            return annotateXMLPattern(pattern, resolvedSchema, targetPointer)
        }

        if (schema.isSchema(ARRAY_TYPE, multi = false)) {
            val itemsSchema = schema.items
            val itemsPointer = "$schemaPointer/items"
            return if (schema.xml?.wrapped == true) {
                val annotatedChildren = pattern.pattern.nodes.map { node ->
                    if (node is XMLPattern) annotateXMLPattern(node, itemsSchema, itemsPointer) else node
                }
                pattern.copy(
                    schemaPointer = schemaPointer,
                    pattern = pattern.pattern.copy(nodes = annotatedChildren)
                )
            } else {
                annotateXMLPattern(pattern, itemsSchema, itemsPointer)
            }
        }

        val withPointer = pattern.copy(schemaPointer = schemaPointer)
        if (!schema.isSchema(OBJECT_TYPE, multi = false)) return withPointer

        val allProperties = schema.properties.orEmpty()
        val nodeProperties = allProperties.filter { it.value.xml?.attribute != true }
        val attributeProperties = allProperties.filter { it.value.xml?.attribute == true }

        val childByName = withPointer.pattern.nodes.filterIsInstance<XMLPattern>().associateBy { it.pattern.name }
        val annotatedChildren = nodeProperties.mapNotNull { (propertyName, propertySchema) ->
            val xmlName = propertySchema.xml?.name ?: propertyName
            val child = childByName[xmlName] ?: return@mapNotNull null
            val childPointer = "$schemaPointer/properties/${escapeJsonPointer(propertyName)}"
            xmlName to annotateXMLPattern(child, propertySchema, childPointer)
        }.toMap()
        val annotatedNodes = withPointer.pattern.nodes.map { node ->
            if (node is XMLPattern) annotatedChildren[node.pattern.name] ?: node else node
        }

        val requiredAttributeNames = schema.required.orEmpty().toSet()
        val attributePointers = attributeProperties.mapKeys { (name, _) ->
            if (name in requiredAttributeNames) name else withOptionality(name)
        }.mapValues { (propertyName, _) ->
            "$schemaPointer/properties/${escapeJsonPointer(withoutOptionality(propertyName))}"
        }

        return withPointer.copy(
            pattern = withPointer.pattern.copy(nodes = annotatedNodes),
            attributePointers = attributePointers
        )
    }

    private fun annotateAnyPattern(pattern: AnyPattern, branchSchemas: List<Schema<*>>?, schemaPointer: String): AnyPattern {
        val variants = annotateBranchVariants(pattern.pattern, branchSchemas, schemaPointer, "oneOf") ?: return pattern
        return pattern.copy(pattern = variants)
    }

    private fun annotateAnyOfPattern(pattern: AnyOfPattern, branchSchemas: List<Schema<*>>?, schemaPointer: String): AnyOfPattern {
        val variants = annotateBranchVariants(pattern.pattern, branchSchemas, schemaPointer, "anyOf") ?: return pattern
        // Reconstruct rather than copy: AnyOfPattern's private `delegate: AnyPattern` is
        // constructed from the constructor's `pattern` parameter, and a data-class copy
        // keeps the original delegate (with the un-annotated variants) — its matches()
        // would still consult the stale list. A fresh constructor invocation rebuilds the
        // delegate with the annotated variants.
        return AnyOfPattern(
            pattern = variants,
            typeAlias = pattern.typeAlias,
            example = pattern.example,
            discriminator = pattern.discriminator,
            extensions = pattern.extensions,
            schemaPointer = schemaPointer
        )
    }

    private fun annotateBranchVariants(
        variants: List<Pattern>,
        branchSchemas: List<Schema<*>>?,
        schemaPointer: String,
        keyword: String
    ): List<Pattern>? {
        if (branchSchemas == null) return null

        if (keyword != "oneOf") {
            if (variants.size != branchSchemas.size) return null
            return variants.mapIndexed { index, variant ->
                annotateWithPropertyPointers(variant, branchSchemas[index], "$schemaPointer/$keyword/$index")
            }
        }

        // oneOf drops nullable empty-object members and appends a single NullPattern, so the
        // variant list no longer lines up positionally with the declared schemas. Pair each
        // non-null variant with its originating schema and use that schema's original index.
        val schemasWithVariant = branchSchemas.withIndex().filterNot { nullableEmptyObject(it.value) }
        if (variants.count { it !is NullPattern } != schemasWithVariant.size) return null
        var cursor = 0
        return variants.map { variant ->
            if (variant is NullPattern) return@map variant
            val (originalIndex, schema) = schemasWithVariant[cursor++]
            annotateWithPropertyPointers(variant, schema, "$schemaPointer/$keyword/$originalIndex")
        }
    }

    private fun annotateJsonObjectPattern(pattern: JSONObjectPattern, schema: Schema<*>?, schemaPointer: String): JSONObjectPattern {
        if (schema?.`$ref` != null) {
            val targetPointer = sourcePointerForRefUseSite(schemaPointer, schema.`$ref`)
            val (_, resolvedSchema) = resolveReferenceToSchema(schema.`$ref`, CollectorContext())
            return annotateJsonObjectPattern(pattern, resolvedSchema, targetPointer)
        }
        val propertySources = collectPropertySources(schema, schemaPointer)
        val pointers = propertySources.mapValues { (_, source) -> source.first }
        val annotatedPropertyPatterns = pattern.pattern.mapValues { (key, propertyPattern) ->
            val rawName = withoutOptionality(key)
            val (nestedPointer, nestedSchema) = propertySources[rawName] ?: return@mapValues propertyPattern
            annotateWithPropertyPointers(propertyPattern, nestedSchema, nestedPointer)
        }
        return pattern.copy(
            pattern = annotatedPropertyPatterns,
            propertyPointers = pointers,
            schemaPointer = schemaPointer
        )
    }

    private fun collectPropertySources(schema: Schema<*>?, basePointer: String): Map<String, Pair<String, Schema<*>>> {
        if (schema == null) return emptyMap()
        val sources = linkedMapOf<String, Pair<String, Schema<*>>>()
        schema.properties.orEmpty().forEach { (name, propertySchema) ->
            sources[name] = "$basePointer/properties/${escapeJsonPointer(name)}" to propertySchema
        }
        schema.allOf.orEmpty().forEachIndexed { index, constituent ->
            val (constituentPointer, constituentSchema) = constituent.`$ref`?.let { ref ->
                val componentName = ref.substringAfterLast("/")
                val refSchema = parsedOpenApi.components?.schemas?.get(componentName) ?: return@forEachIndexed
                sourcePointerForRefUseSite("$basePointer/allOf/$index", ref) to refSchema
            } ?: ("$basePointer/allOf/$index" to constituent)
            sources.putAll(collectPropertySources(constituentSchema, constituentPointer))
        }
        return sources
    }

    private fun formContentPointers(schema: Schema<*>?, schemaPointer: String): Map<String, String> {
        if (schema?.`$ref` != null) {
            val targetPointer = sourcePointerForRefUseSite(schemaPointer, schema.`$ref`)
            val (_, resolvedSchema) = resolveReferenceToSchema(schema.`$ref`, CollectorContext())
            return collectPropertySources(resolvedSchema, targetPointer).mapValues { (_, source) -> source.first }
        }
        return collectPropertySources(schema, schemaPointer).mapValues { (_, source) -> source.first }
    }

    private fun annotateListPattern(pattern: ListPattern, schema: Schema<*>?, schemaPointer: String): ListPattern {
        if (schema?.`$ref` != null) {
            val targetPointer = sourcePointerForRefUseSite(schemaPointer, schema.`$ref`)
            val (_, resolvedSchema) = resolveReferenceToSchema(schema.`$ref`, CollectorContext())
            return annotateListPattern(pattern, resolvedSchema, targetPointer)
        }
        val itemsPointer = "$schemaPointer/items"
        val annotatedInner = annotateWithPropertyPointers(pattern.pattern, schema?.items, itemsPointer)
        return pattern.copy(pattern = annotatedInner, itemsPointer = itemsPointer)
    }

    private data class ProjectedExternalRefUse(
        val refUse: ExternalRefUse,
        val modelPointer: String,
        // The $ref use-site hops taken to reach this ref, head-first (entry spec first), including
        // this ref's own use-site. Becomes the `via` chain of every location under its projection.
        val via: List<SourceLocation>,
    )

    private fun useSiteLocation(file: String, pointer: String): SourceLocation? {
        val node = sourceMapFor(file)[pointer] ?: return null
        return SourceLocation(File(file).invariantSeparatorsPath, node.line, node.column, pointer)
    }

    // Recovers where each external source subtree appears in the resolved parser model, along with
    // the chain of $ref use-sites that led there (first-seen wins, so the chain is the shortest path
    // discovered by the BFS). External schemas may be imported as renamed internal refs
    // (Payload -> Payload_1), while whole-file PathItem/response/requestBody refs are usually
    // inlined at the use site.
    private val externalSourceProjections: Map<ExternalSourceProjection, List<SourceLocation>> by lazy {
        val projections = LinkedHashMap<ExternalSourceProjection, List<SourceLocation>>()
        val refUsesBySourceFile = externalRefUses.groupBy { it.sourceFile }
        val queue = ArrayDeque(
            externalRefUses
                .filter { it.sourceFile == entryFileKey }
                .map { ProjectedExternalRefUse(it, it.sourcePointer, listOfNotNull(useSiteLocation(it.sourceFile, it.sourcePointer))) }
        )

        while (queue.isNotEmpty()) {
            val projectedRefUse = queue.removeFirst()
            val refUse = projectedRefUse.refUse
            if (refUse.isWholeDocumentSelfRef()) continue

            targetPointersFor(refUse, projectedRefUse.modelPointer).forEach { targetPointer ->
                val projection = ExternalSourceProjection(
                    sourceFile = refUse.targetFile,
                    sourceBasePointer = refUse.targetBasePointer,
                    targetPointer = targetPointer,
                )

                if (projection !in projections) {
                    projections[projection] = projectedRefUse.via
                    refUsesBySourceFile[projection.sourceFile].orEmpty()
                        .filter { projection.contains(it.sourceFile, it.sourcePointer) }
                        .mapTo(queue) { childRefUse ->
                            ProjectedExternalRefUse(
                                childRefUse,
                                projection.targetPointerFor(childRefUse.sourcePointer),
                                projectedRefUse.via + listOfNotNull(useSiteLocation(childRefUse.sourceFile, childRefUse.sourcePointer)),
                            )
                        }
                }
            }
        }

        projections
    }

    private fun ExternalRefUse.isWholeDocumentSelfRef(): Boolean =
        targetFile == sourceFile && targetBasePointer.isEmpty()

    private fun targetPointersFor(refUse: ExternalRefUse, modelPointer: String): List<String> {
        val modelRef = parsedOpenApiModel.at(modelPointer).path($$"$ref").asText("").takeIf { it.startsWith("#/") }
        if (modelRef != null) return listOf(modelRef.removePrefix("#"))

        return listOfNotNull(
            modelPointer,
            refUse.targetBasePointer.takeIf { it.isNotEmpty() && it !in sourceMapCache[entryFileKey].orEmpty() },
        ).distinct()
    }

    private val sourceLocations: Map<String, SourceLocation> by lazy {
        externalRefUses // force discovery so sourceMapCache holds every reachable external file
        val locations = mutableMapOf<String, SourceLocation>()
        val entryMap = sourceMapCache[entryFileKey].orEmpty()
        entryMap.forEach { (pointer, node) ->
            locations[pointer] = SourceLocation(entryFileKey, node.line, node.column, pointer)
        }
        externalSourceProjections.forEach { (projection, via) ->
            val displayPath = File(projection.sourceFile).invariantSeparatorsPath
            sourceMapFor(projection.sourceFile).forEach { (pointer, node) ->
                if (projection.contains(projection.sourceFile, pointer)) {
                    val targetPointer = projection.targetPointerFor(pointer)
                    locations[targetPointer] = SourceLocation(displayPath, node.line, node.column, pointer, via = via)
                }
            }
        }
        locations
    }

    private fun resolveRequestBody(operation: Operation, collectorContext: CollectorContext): Pair<RequestBody, CollectorContext>? {
        return operation.requestBody?.`$ref`?.let {
            resolveReferenceToRequestBody(it, collectorContext.at("requestBody"))
        } ?: operation.requestBody?.let {
            it to collectorContext.at("requestBody")
        }
    }

    private fun toSecurityScheme(schemeName: String, securityScheme: SecurityScheme, collectorContext: CollectorContext): OpenAPISecurityScheme? {
        val securitySchemeConfiguration = securityConfiguration?.getOpenAPISecurityScheme(schemeName)
        val normalizedScheme = securityScheme.scheme?.lowercase()

        if (securityScheme.type == SecurityScheme.Type.OAUTH2) {
            return BearerSecurityScheme(
                configuredToken = getSecurityTokenForBearerScheme(specmaticConfig, securitySchemeConfiguration, schemeName),
                authentication = BearerAuthentication.OAuth2(
                    schemeName = schemeName,
                    reference = securityScheme.`get$ref`(),
                    description = securityScheme.description,
                    extensions = securityScheme.extensions?.toMap(),
                    flows = securityScheme.flows?.let { flows ->
                        OpenApiOAuthFlows(
                            extensions = flows.extensions?.toMap(),
                            implicit = flows.implicit?.toOpenApiMetadata(),
                            password = flows.password?.toOpenApiMetadata(),
                            clientCredentials = flows.clientCredentials?.toOpenApiMetadata(),
                            authorizationCode = flows.authorizationCode?.toOpenApiMetadata(),
                        )
                    },
                ),
            )
        }

        if (securityScheme.type == SecurityScheme.Type.OPENIDCONNECT) {
            return BearerSecurityScheme(
                configuredToken = getSecurityTokenForBearerScheme(specmaticConfig, securitySchemeConfiguration, schemeName),
                authentication = BearerAuthentication.OpenIdConnect(
                    schemeName = schemeName,
                    reference = securityScheme.`get$ref`(),
                    description = securityScheme.description,
                    extensions = securityScheme.extensions?.toMap(),
                    openIdConnectUrl = securityScheme.openIdConnectUrl,
                ),
            )
        }

        if (normalizedScheme == BEARER_SECURITY_SCHEME) {
            return toBearerSecurityScheme(securitySchemeConfiguration, schemeName)
        }

        if (securityScheme.type == SecurityScheme.Type.APIKEY) {
            val apiKey = getSecurityTokenForApiKeyScheme(specmaticConfig, securitySchemeConfiguration, schemeName)
            if (securityScheme.`in` == SecurityScheme.In.HEADER) return APIKeyInHeaderSecurityScheme(
                apiKey = apiKey,
                name = securityScheme.name,
                schemeName = schemeName,
            )

            if (securityScheme.`in` == SecurityScheme.In.QUERY) return APIKeyInQueryParamSecurityScheme(
                apiKey = apiKey,
                name = securityScheme.name,
                schemeName = schemeName,
            )
        }

        if (securityScheme.type == SecurityScheme.Type.HTTP && normalizedScheme == BASIC_SECURITY_SCHEME) {
            return toBasicAuthSecurityScheme(securitySchemeConfiguration, schemeName)
        }

        collectorContext.record(
            message = "Specmatic only supports oauth2, openIdConnect, bearer, basic, and api key authentication (header, query) security schemes at the moment, ignoring this scheme",
            ruleViolation = OpenApiLintViolations.UNSUPPORTED_FEATURE
        )
        return null
    }

    private fun toBearerSecurityScheme(
        securitySchemeConfiguration: SecuritySchemeConfiguration?,
        schemeName: String,
    ): BearerSecurityScheme {
        val token = getSecurityTokenForBearerScheme(specmaticConfig, securitySchemeConfiguration, schemeName)
        return BearerSecurityScheme(
            configuredToken = token,
            authentication = BearerAuthentication.HttpBearer(schemeName),
        )
    }

    private fun OAuthFlow.toOpenApiMetadata() = OpenApiOAuthFlow(
        tokenUrl = tokenUrl,
        refreshUrl = refreshUrl,
        scopes = scopes?.toMap(),
        extensions = extensions?.toMap(),
        authorizationUrl = authorizationUrl,
    )

    private fun toBasicAuthSecurityScheme(
        securitySchemeConfiguration: SecuritySchemeConfiguration?,
        schemeName: String,
    ): BasicAuthSecurityScheme {
        val token = getSecurityTokenForBasicAuthScheme(specmaticConfig, securitySchemeConfiguration, schemeName)
        return BasicAuthSecurityScheme(token = token, schemeName = schemeName)
    }

    private fun toFormFields(mediaType: MediaType, collectorContext: CollectorContext): Map<String, Pattern> {
        val resolvedSchema = resolveSchemaIfRef(mediaType.schema, collectorContext = collectorContext)
        val requiredFields = resolvedSchema.resolvedSchema.required.orEmpty().toSet()
        return resolvedSchema.resolvedSchema.properties.orEmpty().map { (formFieldName, formFieldValue) ->
            val formFieldContext = resolvedSchema.collectorContext.at("properties").at(formFieldName)
            val fieldNameWithPresence = if (formFieldName in requiredFields) formFieldName else withOptionality(formFieldName)
            fieldNameWithPresence to toSpecmaticPattern(
                schema = formFieldValue, typeStack = emptyList(),
                jsonInFormData = isJsonInString(mediaType, formFieldName),
                collectorContext = formFieldContext
            )
        }.toMap()
    }

    private fun isJsonInString(
        mediaType: MediaType, formFieldName: String?
    ) = if (mediaType.encoding.isNullOrEmpty()) false
    else mediaType.encoding[formFieldName]?.contentType == "application/json"

    private fun List<Schema<Any>>.impliedDiscriminatorMappings(): Map<String, String> {
        return this.filter { it.`$ref` != null }.associate {
            val dataTypeName = it.`$ref`.split("/").last()
            val targetSchema = it.`$ref`
            dataTypeName to targetSchema
        }
    }

    private fun toSpecmaticPattern(mediaType: MediaType, jsonInFormData: Boolean = false, collectorContext: CollectorContext, contentType: String = ""): Pattern {
        val defaultSchemaDecision by lazy(LazyThreadSafetyMode.NONE) {
            when {
                contentType.contains("json", true) || contentType.contains("form-data", true) -> ObjectSchema().apply { additionalProperties = true } to "free-form object"
                contentType.contains("text", true) || contentType.contains("xml", true) -> StringSchema() to "string"
                else -> BinarySchema() to "binary"
            }
        }

        val resolvedSchema = collectorContext.requirePojo(
            isWarning = true,
            message = { "No schema property defined under mediaType $contentType" },
            fallbackHint = "Using a ${defaultSchemaDecision.second} schema.",
            ruleViolation = { OpenApiLintViolations.MISSING_SCHEMA },
            extract = { mediaType.schema },
            createDefault = { defaultSchemaDecision.first }
        )

        return toSpecmaticPattern(
            schema = resolvedSchema,
            typeStack = emptyList(),
            jsonInFormData = jsonInFormData,
            collectorContext = collectorContext.at("schema")
        )
    }

    private data class DiscriminatorDeclaration(val discriminator: OpenApiDiscriminator, val context: CollectorContext)

    private fun collectDiscriminatorDeclarationsFromSchemaAndAllOfs(
        schema: Schema<*>,
        context: CollectorContext,
        visitedReferences: Set<String> = emptySet()
    ): List<DiscriminatorDeclaration> {
        val reference = schema.`$ref`

        if (reference != null) {
            if (reference in visitedReferences) return emptyList()
            val resolved = resolveSchemaIfRef(schema, collectorContext = context)
            return collectDiscriminatorDeclarationsFromSchemaAndAllOfs(
                schema = resolved.resolvedSchema,
                context = resolved.collectorContext,
                visitedReferences = visitedReferences + reference
            )
        }

        val discriminatorDeclarationAtRoot = schema.discriminator?.let {
            DiscriminatorDeclaration(it, context)
        }
        val discriminatorDeclarationsAtSchemaLevel = schema.allOf.orEmpty().flatMapIndexed { index, parent ->
            collectDiscriminatorDeclarationsFromSchemaAndAllOfs(
                schema = parent,
                context = context.at("allOf").at(index),
                visitedReferences = visitedReferences
            )
        }

        return when (discriminatorDeclarationAtRoot) {
            null -> discriminatorDeclarationsAtSchemaLevel
            else -> listOf(discriminatorDeclarationAtRoot) + discriminatorDeclarationsAtSchemaLevel
        }
    }

    private fun selectDiscriminatorFrom(declarations: List<DiscriminatorDeclaration>): DiscriminatorDeclaration? {
        val firstExplicitDiscriminatorDeclaration = declarations.firstOrNull {
            it.discriminator.mapping.isNullOrEmpty().not()
        }

        val selectedDiscriminatorDeclaration = firstExplicitDiscriminatorDeclaration
            ?: declarations.firstOrNull()
            ?: return null
        val selectedDiscriminator = selectedDiscriminatorDeclaration.discriminator
        val selectionReason = if (selectedDiscriminator.mapping.isNullOrEmpty())
            "it is the first declaration"
        else
            "it is the first declaration with explicit mappings"

        fun OpenApiDiscriminator.mappingsDescription(): String =
            if (mapping.isNullOrEmpty()) "with implicit mappings" else "with mappings $mapping"

        declarations.forEach { declaration ->
            val discriminator = declaration.discriminator
            if (discriminator.propertyName != selectedDiscriminator.propertyName ||
                discriminator.mapping.orEmpty() != selectedDiscriminator.mapping.orEmpty()
            ) {
                val message =
                    """Conflicting discriminator declarations: ${declaration.context.pathOrRoot} uses property ${discriminator.propertyName} ${discriminator.mappingsDescription()}, while ${selectedDiscriminatorDeclaration.context.pathOrRoot} uses property ${selectedDiscriminator.propertyName} ${selectedDiscriminator.mappingsDescription()}."""
                declaration.context.at("discriminator").record(
                    ruleViolation = OpenApiLintViolations.CONFLICTING_DISCRIMINATOR_MAPPING,
                    message = message,
                    fallbackHint = "Using declaration at ${selectedDiscriminatorDeclaration.context.pathOrRoot} because $selectionReason."
                )
            }
        }

        return selectedDiscriminatorDeclaration
    }

    private fun resolveDeepAllOfs(
        schema: Schema<*>,
        discriminatorDetails: DiscriminatorDetails,
        typeStack: Set<String>,
        topLevel: Boolean,
        collectorContext: CollectorContext,
        selectedDiscriminator: OpenApiDiscriminator? = schema.discriminator
    ): Pair<List<DeepAllOfSchema>, DiscriminatorDetails> {
        // Pair<String [property name], Map<String [possible value], Pair<String [Schema name derived from the ref], Schema<Any> [reffed schema]>>>
        val newDiscriminatorDetailsDetails: Triple<String, Map<String, Pair<String, List<DeepAllOfSchema>>>, DiscriminatorDetails>? = if (!topLevel) null else selectedDiscriminator?.takeUnless { it.mapping.isNullOrEmpty() }?.let { rawDiscriminator ->
            rawDiscriminator.propertyName?.let { propertyName ->
                val mapping = rawDiscriminator.mapping ?: emptyMap()

                validateMappings(mapping, collectorContext)
                val mappingWithSchemaListAndDiscriminator =
                    mapping.entries.mapNotNull { (discriminatorValue, refPath) ->
                        val (mappedSchemaName, mappedSchema) = resolveReferenceToSchema(refPath, collectorContext)
                        val mappedComponentName = extractComponentName(refPath, collectorContext)
                        if (mappedComponentName !in typeStack) {
                            val value = mappedSchemaName to resolveDeepAllOfs(
                                mappedSchema,
                                discriminatorDetails,
                                typeStack + mappedComponentName,
                                topLevel = false,
                                collectorContext = collectorContext,
                            )
                            discriminatorValue to value
                        } else {
                            null
                        }
                    }.toMap()

                val discriminatorsFromResolvedMappingSchemas = mappingWithSchemaListAndDiscriminator.values.map { (_, discriminator) ->
                    discriminator.second
                }

                val mergedDiscriminatorDetailsFromMappingSchemas = discriminatorsFromResolvedMappingSchemas.fold(DiscriminatorDetails()) { acc, discriminator ->
                    acc.plus(discriminator)
                }

                val mappingWithSchema: Map<String, Pair<String, List<DeepAllOfSchema>>> = mappingWithSchemaListAndDiscriminator.mapValues { entry: Map.Entry<String, Pair<String, Pair<List<DeepAllOfSchema>, DiscriminatorDetails>>> ->
                    entry.value.first to (entry.value.second.first)
                }

                Triple(propertyName, mappingWithSchema, mergedDiscriminatorDetailsFromMappingSchemas)
            }
        }

        val schemasToProcess = schema.allOf.orEmpty().withIndex().map {
            Pair(collectorContext.at("allOf").at(it.index), it.value)
        }.plus(
            Pair(first = collectorContext, second = schema)
        )

        val allOfs = schemasToProcess.mapNotNull { (schemaContext, constituentSchema) ->
            if (constituentSchema.`$ref` == null) {
                return@mapNotNull listOf(DeepAllOfSchema(constituentSchema, patternName = null, schemaContext)) to discriminatorDetails
            }

            val resolvedRefDetails = resolveSchemaIfRef(constituentSchema, collectorContext = schemaContext)
            if (resolvedRefDetails.componentName in typeStack) return@mapNotNull null
            resolveDeepAllOfs(
                resolvedRefDetails.resolvedSchema,
                discriminatorDetails.plus(newDiscriminatorDetailsDetails),
                typeStack + resolvedRefDetails.componentName,
                topLevel = false,
                collectorContext = resolvedRefDetails.collectorContext
            )
        }

        val discriminatorDetailsForThisLevel = newDiscriminatorDetailsDetails?.let {
            DiscriminatorDetails().plus(it)
        } ?: DiscriminatorDetails()

        return allOfs.fold(Pair(emptyList(), discriminatorDetailsForThisLevel)) { acc, item ->
            val (accSchemas, accDiscriminator) = acc
            val (additionalSchemas, additionalSchemasDiscriminator) = item
            accSchemas.plus(additionalSchemas) to accDiscriminator.plus(additionalSchemasDiscriminator)
        }
    }

    private fun toSpecmaticPattern(schema: Schema<*>?, typeStack: List<String>, patternName: String = "", jsonInFormData: Boolean = false, collectorContext: CollectorContext): Pattern {
        val debugMessage =
            if (patternName.isNotBlank() && collectorContext.hasPath) {
                "Processing schema $patternName at ${collectorContext.path}"
            } else if (patternName.isNotBlank()) {
                "Processing schema $patternName"
            } else if (collectorContext.hasPath) {
                "Processing schema at ${collectorContext.path}"
            } else {
                "Processing inline schema"
            }

        logger.debug(debugMessage)

        if (patternName.isNotBlank()) {
            val preExistingResult = patterns["($patternName)"]
            if (preExistingResult != null) return preExistingResult
            if (typeStack.filter { it == patternName }.size > 1) return DeferredPattern("($patternName)")
        }

        val schemaToProcess = collectorContext.requirePojo(
            message = { "No schema defined" },
            fallbackHint = "Accepting any value.",
            ruleViolation = { OpenApiLintViolations.MISSING_SCHEMA },
            extract = { schema },
            createDefault = { Schema<Any>() }
        )

        val pattern = schemaToProcess.toSpecmaticPattern(patternName, typeStack, collectorContext)
        val withFormData = if (pattern.instanceOf(JSONObjectPattern::class) && jsonInFormData) {
            PatternInStringPattern(patterns.getOrDefault("($patternName)", StringPattern()), "($patternName)")
        } else {
            pattern
        }

        return when (schemaToProcess.isNullable()) {
            false -> withFormData
            true -> withFormData.toNullable(schemaToProcess.extractFirstExampleAsString())
        }
    }

    private fun handleMultiType(schema: Schema<*>, collectorContext: CollectorContext, typeStack: List<String>, patternName: String, types: List<String>, example: String? = null): Pattern {
        val typeContext = collectorContext.at("type")
        val patterns = types.mapIndexed { index, singleType ->
            val indexTypeContext = typeContext.at(index)
            val singleTypeSchema = SchemaUtils.cloneWithType(schema, singleType)
            toSpecmaticPattern(singleTypeSchema, typeStack, collectorContext = indexTypeContext)
        }
        return AnyOfPattern(pattern = patterns, typeAlias = "($patternName)", example = example)
    }

    private fun Schema<*>.isPureSingleSchemaAllOf(): Boolean {
        return this.xml == null &&
        this.items == null &&
        this.allOf?.size == 1 &&
        this.discriminator == null &&
        this.required.isNullOrEmpty() &&
        this.properties.isNullOrEmpty() &&
        this.additionalProperties == null
    }

    private fun composePropertiesIntoASchemaProperty(
        schemas: List<DeepAllOfSchema>,
        discriminator: DiscriminatorDetails,
        implicitDiscriminatorProperty: String?,
        aliasName: String,
        typeStack: List<String>,
        extensions: MutableMap<String, Any>?
    ): SchemaProperty {
        val requiredFields = schemas.flatMap { it.schema.required.orEmpty() }.distinct()
        val propertyNames = schemas.flatMap { it.schema.properties.orEmpty().keys }.toSet()

        return schemas.map { (constituentSchema, _, context) ->
            SchemaProperty(
                extensions = constituentSchema.extensions.orEmpty(),
                properties = toSchemaProperties(
                    schema = constituentSchema,
                    requiredFields = requiredFields,
                    patternName = aliasName,
                    typeStack = typeStack,
                    discriminatorDetails = discriminator,
                    collectorContext = context,
                    requiredFieldPropertyNames = propertyNames,
                    implicitDiscriminatorProperty = implicitDiscriminatorProperty
                )
            )
        }.fold(
            SchemaProperty(extensions = extensions.orEmpty(), properties = emptyMap())
        ) { accumulated, entry ->
            accumulated.copy(
                extensions = accumulated.extensions.plus(entry.extensions),
                properties = combine(entry.properties, accumulated.properties)
            )
        }
    }

    private fun handleAllOf(schema: Schema<*>, typeStack: List<String>, patternName: String, collectorContext: CollectorContext): Pattern {
        if (schema.isPureSingleSchemaAllOf()) {
            val schemaContext = collectorContext.at("allOf").at(0)
            val pattern = toSpecmaticPattern(schema.allOf.single(), typeStack, patternName = patternName, collectorContext = schemaContext)
            return cacheComponentPattern(patternName, annotateAllOfPattern(pattern, schema, patternName))
        }

        val discriminatorDeclarations = collectDiscriminatorDeclarationsFromSchemaAndAllOfs(schema, collectorContext)
        val selectedDiscriminatorDeclaration = selectDiscriminatorFrom(discriminatorDeclarations)
        val selectedDiscriminator = selectedDiscriminatorDeclaration?.discriminator

        val implicitDiscriminatorProperty = selectedDiscriminator?.propertyName.takeIf {
            selectedDiscriminator?.mapping.isNullOrEmpty()
        }

        val (deepListOfAllOfs, allDiscriminators) = resolveDeepAllOfs(
            schema = schema,
            discriminatorDetails = DiscriminatorDetails(),
            typeStack = emptySet(),
            topLevel = true,
            collectorContext = collectorContext,
            selectedDiscriminator = selectedDiscriminator
        )
        val schemaProperties = allDiscriminators.explode().map { discriminator ->
            composePropertiesIntoASchemaProperty(
                schemas = deepListOfAllOfs + discriminator.schemas,
                discriminator = discriminator,
                implicitDiscriminatorProperty = implicitDiscriminatorProperty,
                aliasName = patternName,
                typeStack = typeStack,
                extensions = schema.extensions
            )
        }

        val oneOfPatterns = buildPatternsFromAllOfOneOfBranches(
            allOfSchemas = deepListOfAllOfs,
            patternName = patternName,
            enclosingDiscriminator = selectedDiscriminatorDeclaration,
            typeStack = typeStack,
            schemaExtensions = schema.extensions
        )

        return when {
            oneOfPatterns.isNotEmpty() -> {
                oneOfPatterns.toPatternOrAny(typeAlias = "($patternName)")
            }
            allDiscriminators.isNotEmpty() -> {
                createDiscriminatorPattern(
                    mapping = selectedDiscriminator?.mapping.orEmpty(),
                    properties = schemaProperties,
                    discriminators = allDiscriminators,
                    aliasName = patternName
                )
            }
            else -> {
                createObjectPattern(schemaProperties, patternName)
            }
        }.let {
            annotateAllOfPattern(it, schema, patternName)
        }.let {
            cacheComponentPattern(patternName, it)
        }
    }

    private fun buildPatternsFromAllOfOneOfBranches(
        allOfSchemas: List<DeepAllOfSchema>,
        patternName: String,
        enclosingDiscriminator: DiscriminatorDeclaration?,
        typeStack: List<String>,
        schemaExtensions: MutableMap<String, Any>?
    ): List<JSONObjectPattern> {
        return allOfSchemas.filter {
            it.schema.oneOf != null
        }.flatMap { (oneOfConstituent, _, context) ->
            oneOfConstituent.oneOf.flatMapIndexed { index, branch ->
                buildPatternsForOneOfBranch(
                    branchSchema = branch,
                    oneOfIndex = index,
                    oneOfSchema = oneOfConstituent,
                    allOfSchemas = allOfSchemas,
                    patternName = patternName,
                    enclosingDiscriminator = enclosingDiscriminator,
                    typeStack = typeStack,
                    schemaExtensions = schemaExtensions,
                    oneOfContext = context
                )
            }
        }
    }

    private fun buildPatternsForOneOfBranch(
        branchSchema: Schema<Any>,
        oneOfIndex: Int,
        oneOfSchema: Schema<*>,
        allOfSchemas: List<DeepAllOfSchema>,
        patternName: String,
        enclosingDiscriminator: DiscriminatorDeclaration?,
        typeStack: List<String>,
        schemaExtensions: MutableMap<String, Any>?,
        oneOfContext: CollectorContext
    ): List<JSONObjectPattern> {
        val resolvedBranch = resolveSchemaIfRef(
            schema = branchSchema,
            patternName = patternName,
            collectorContext = oneOfContext.at("oneOf").at(oneOfIndex)
        )

        val branchDeclarations = listOfNotNull(element = enclosingDiscriminator) +
                collectDiscriminatorDeclarationsFromSchemaAndAllOfs(
                    resolvedBranch
                        .resolvedSchema,
                    resolvedBranch.collectorContext
                )
        val selectedBranchDeclaration = selectDiscriminatorFrom(branchDeclarations)
        val branchDiscriminatorDetails = discriminatorDetailsForSchemaBranch(
            oneOfSchema = oneOfSchema,
            discriminatorDeclaration = selectedBranchDeclaration,
            branchComponentName = resolvedBranch.componentName
        )

        val branchSchemas = resolveDeepAllOfs(
            schema = resolvedBranch.resolvedSchema,
            discriminatorDetails = DiscriminatorDetails(),
            typeStack = emptySet(),
            topLevel = false,
            collectorContext = resolvedBranch.collectorContext
        ).first + allOfSchemas

        return branchDiscriminatorDetails.map { discriminatorDetails ->
            val properties = composePropertiesIntoASchemaProperty(
                schemas = branchSchemas,
                discriminator = discriminatorDetails,
                implicitDiscriminatorProperty = null,
                aliasName = resolvedBranch.componentName,
                typeStack = typeStack,
                extensions = schemaExtensions
            )
            toJSONObjectPattern(
                properties.properties,
                "(${resolvedBranch.componentName})",
                properties.extensions
            )
        }
    }

    private fun discriminatorDetailsForSchemaBranch(
        oneOfSchema: Schema<*>,
        discriminatorDeclaration: DiscriminatorDeclaration?,
        branchComponentName: String
    ): List<DiscriminatorDetails> {
        val discriminator = discriminatorDeclaration?.discriminator ?: return listOf(DiscriminatorDetails())

        return discriminatorMappingsFrom(
            discriminator = discriminator,
            schemaList = oneOfSchema.oneOf,
            collectorContext = discriminatorDeclaration.context
        ).filterValues {
            componentNameFromReference(it) == branchComponentName
        }.map { (value, _) ->
            DiscriminatorDetails.forMapping(
                propertyName = discriminator.propertyName,
                discriminatorValue = value,
                schemaName = branchComponentName
            )
        }
    }

    private fun annotateAllOfPattern(pattern: Pattern, schema: Schema<*>, patternName: String): Pattern {
        if (pattern !is JSONObjectPattern || patternName.isBlank()) return pattern
        val componentPointer = "/components/schemas/${escapeJsonPointer(patternName)}"
        val pointers = buildAllOfPropertyPointers(schema, componentPointer)
        if (pointers.isEmpty()) return pattern
        return pattern.copy(propertyPointers = pointers, schemaPointer = componentPointer)
    }

    private fun buildAllOfPropertyPointers(schema: Schema<*>, basePointer: String): Map<String, String> {
        return collectPropertySources(schema, basePointer).mapValues { (_, source) -> source.first }
    }

    private fun resolveSchemaIfRef(schema: Schema<*>?, patternName: String? = null, collectorContext: CollectorContext): ResolvedRef {
        val schemaToProcess = collectorContext.requirePojo(
            message = { "No schema defined" },
            fallbackHint = "Accepting any value.",
            ruleViolation = { OpenApiLintViolations.MISSING_SCHEMA },
            extract = { schema },
            createDefault = { Schema<Any>() }
        )

        if (schemaToProcess.`$ref` == null) return ResolvedRef(patternName.orEmpty(), schemaToProcess, schemaToProcess, collectorContext)
        return resolveSchema(schemaToProcess, collectorContext)
    }

    internal fun resolveSchemaIfRefElseAtSchema(schema: Schema<*>, collectorContext: CollectorContext): Pair<Schema<*>, CollectorContext> {
        val schemaToProcess = collectorContext.requirePojo(
            message = { "No schema defined" },
            fallbackHint = "Accepting any value.",
            ruleViolation = { OpenApiLintViolations.MISSING_SCHEMA },
            extract = { schema },
            createDefault = { Schema<Any>() }
        )

        if (schemaToProcess.`$ref` == null) return Pair(schemaToProcess, collectorContext.at("schema"))
        return resolveSchema(schemaToProcess, collectorContext.at("schema")).let { Pair(it.resolvedSchema, it.collectorContext) }
    }

    private fun List<Pattern>.toPatternOrAny(typeAlias: String? = null): Pattern {
        return singleOrNull() ?: AnyPattern(this, typeAlias = typeAlias, extensions = emptyMap())
    }

    private fun createDiscriminatorPattern(mapping: Map<String, String>, properties: List<SchemaProperty>, discriminators: DiscriminatorDetails, aliasName: String): AnyPattern {
        val patterns = properties.zip(discriminators.schemaNames).map { (prop, schemaName) ->
            toJSONObjectPattern(prop.properties, "($schemaName)", prop.extensions)
        }

        val discriminatorObj = Discriminator.create(
            discriminators.key,
            discriminators.values.toSet(),
            mapping
        )

        return AnyPattern(pattern = patterns, discriminator = discriminatorObj, typeAlias = "($aliasName)")
    }

    private fun createObjectPattern(properties: List<SchemaProperty>, aliasName: String): Pattern {
        val patterns = properties.map { prop ->
            toJSONObjectPattern(prop.properties, "($aliasName)", prop.extensions)
        }

        return patterns.singleOrNull() ?: AnyPattern(patterns, extensions = emptyMap())
    }

    private fun handleOneOf(schema: Schema<*>, typeStack: List<String>, patternName: String, collectorContext: CollectorContext): Pattern {
        val discriminatorProperty = schema.discriminator?.propertyName
        val oneOfContext = collectorContext.at("oneOf")
        reportConflictingBranchDiscriminators(schema, schema.oneOf, collectorContext.at("oneOf"), collectorContext)
        val discriminatorMappings = discriminatorMappingsFrom(
            discriminator = schema.discriminator,
            schemaList = schema.oneOf,
            collectorContext = collectorContext
        )
        val candidatePatterns = schema.oneOf.withIndex().mapNotNull { (index, schema) ->
            val oneOfIndexContext = oneOfContext.at(index)
            if (nullableEmptyObject(schema)) return@mapNotNull null
            val candidate = toSpecmaticPattern(schema = schema, typeStack = typeStack, collectorContext = oneOfIndexContext)

            if (discriminatorProperty == null) candidate
            else {
                recoverBranchDiscriminatorAliases(
                    branch = schema,
                    candidate = candidate,
                    propertyName = discriminatorProperty,
                    mappings = discriminatorMappings,
                    typeStack = typeStack,
                    context = oneOfIndexContext
                )
            }
        }

        val nullable = if (schema.oneOf.any { nullableEmptyObject(it) }) listOf(NullPattern) else emptyList()
        val validDiscriminatorMappings = validateDiscriminatorMappingValues(schema.discriminator, discriminatorMappings, candidatePatterns, collectorContext)

        return AnyPattern(
            candidatePatterns.plus(nullable),
            typeAlias = "(${patternName})",
            discriminator = Discriminator.create(
                discriminatorProperty = schema.discriminator?.propertyName,
                discriminatorValues = validDiscriminatorMappings.keys.toSet(),
                mapping = validDiscriminatorMappings,
            ),
        ).let {
            cacheComponentPattern(patternName, it)
        }
    }

    private fun recoverBranchDiscriminatorAliases(
        branch: Schema<Any>,
        candidate: Pattern,
        propertyName: String,
        mappings: Map<String, String>,
        typeStack: List<String>,
        context: CollectorContext
    ): Pattern {
        if (branch.`$ref` == null) return candidate

        val resolver = Resolver(newPatterns = patterns)
        if (candidate is DeferredPattern && !resolver.hasPattern(candidate.pattern)) return candidate
        val branchPattern = resolvedHop(candidate, resolver) as? JSONObjectPattern ?: return candidate
        val propertyKey = branchPattern.pattern.keys.find { withoutOptionality(it) == propertyName } ?: return candidate
        val synthesizedDiscriminator = branchPattern.pattern.getValue(propertyKey) as? ExactValuePattern ?: return candidate
        if (!synthesizedDiscriminator.discriminator) return candidate

        val resolvedBranch = resolveSchemaIfRef(branch, collectorContext = context)
        val mappedAliases = mappings.filterValues { componentNameFromReference(it) == resolvedBranch.componentName }.keys
        if (mappedAliases.isEmpty() || mappedAliases.all { StringValue(it) == synthesizedDiscriminator.pattern }) return candidate

        val originalPropertyPatterns = originalDiscriminatorPropertyPatterns(resolvedBranch, propertyName, typeStack)
        val allowedAliases = mappedAliases.filter { alias ->
            originalPropertyPatterns.all { propertyPattern ->
                propertyPattern.matches(StringValue(alias), resolver).isSuccess()
            }
        }
        if (allowedAliases.isEmpty()) return candidate

        val recoveredDiscriminator = EnumPattern(values = allowedAliases.map(::StringValue))
        return branchPattern.copy(
            typeAlias = "(${resolvedBranch.componentName})",
            pattern = branchPattern.pattern + (propertyKey to recoveredDiscriminator)
        )
    }

    private fun originalDiscriminatorPropertyPatterns(
        branch: ResolvedRef,
        propertyName: String,
        typeStack: List<String>
    ): List<Pattern> {
        val branchSchemas = resolveDeepAllOfs(
            schema = branch.resolvedSchema,
            discriminatorDetails = DiscriminatorDetails(),
            typeStack = emptySet(),
            topLevel = false,
            collectorContext = branch.collectorContext
        ).first

        return branchSchemas.mapNotNull { constituent ->
            val propertySchema = constituent.schema.properties?.get(propertyName) ?: return@mapNotNull null
            toSpecmaticPattern(
                schema = propertySchema,
                typeStack = typeStack,
                collectorContext = constituent.collectorContext.at("properties").at(propertyName)
            )
        }
    }

    private fun handleAnyOf(schema: Schema<*>, typeStack: List<String>, patternName: String, collectorContext: CollectorContext): Pattern {
        val discriminatorProperty = schema.discriminator?.propertyName
        val anyOfContext = collectorContext.at("anyOf")
        reportConflictingBranchDiscriminators(schema, schema.anyOf, collectorContext.at("anyOf"), collectorContext)
        val discriminatorMappings = discriminatorMappingsFrom(
            discriminator = schema.discriminator,
            schemaList = schema.anyOf,
            collectorContext = collectorContext
        )
        val candidatePatterns = schema.anyOf.mapIndexed { index, subSchema ->
            val anyOfIndexContext = anyOfContext.at(index)
            val candidate = toSpecmaticPattern(schema = subSchema, typeStack = typeStack, collectorContext = anyOfIndexContext)

            if (discriminatorProperty == null) candidate
            else {
                recoverBranchDiscriminatorAliases(
                    branch = subSchema,
                    candidate = candidate,
                    propertyName = discriminatorProperty,
                    mappings = discriminatorMappings,
                    typeStack = typeStack,
                    context = anyOfIndexContext
                )
            }
        }

        val validDiscriminatorMappings = validateDiscriminatorMappingValues(schema.discriminator, discriminatorMappings, candidatePatterns, collectorContext)

        return AnyOfPattern(
            pattern = ensureAllObjectPatternsHaveAdditionalProperties(candidatePatterns),
            typeAlias = "($patternName)",
            discriminator = Discriminator.create(
                discriminatorProperty = schema.discriminator?.propertyName,
                discriminatorValues = validDiscriminatorMappings.keys.toSet(),
                mapping = validDiscriminatorMappings,
            ),
        ).let {
            cacheComponentPattern(patternName, it)
        }
    }

    private fun reportConflictingBranchDiscriminators(
        schema: Schema<*>,
        branches: List<Schema<Any>>,
        branchContext: CollectorContext,
        collectorContext: CollectorContext
    ) {
        val rootLevelDiscriminatorDeclaration = schema.discriminator?.let {
            DiscriminatorDeclaration(it, collectorContext)
        } ?: return

        branches.forEachIndexed { index, branch ->
            val branchLevelDiscriminatorDeclarations =
                collectDiscriminatorDeclarationsFromSchemaAndAllOfs(branch, branchContext.at(index))

            val explicitBranchDeclarations = branchLevelDiscriminatorDeclarations.filter {
                !it.discriminator.mapping.isNullOrEmpty()
            }
            if (rootLevelDiscriminatorDeclaration.discriminator.mapping.isNullOrEmpty() && explicitBranchDeclarations.isNotEmpty()) {
                explicitBranchDeclarations.forEach { declaration ->
                    val message =
                        """Conflicting discriminator declarations: enclosing declaration at ${collectorContext.pathOrRoot} uses implicit values for property ${rootLevelDiscriminatorDeclaration.discriminator.propertyName}, while branch declaration at ${declaration.context.pathOrRoot} uses explicit mappings ${declaration.discriminator.mapping} for property ${declaration.discriminator.propertyName}."""
                    declaration.context.at("discriminator").record(
                        ruleViolation = OpenApiLintViolations.CONFLICTING_DISCRIMINATOR_MAPPING,
                        message = message,
                        fallbackHint = "Using the parent discriminator declaration and ignoring the explicit branch mappings."
                    )
                }
                return@forEachIndexed
            }

            val rootMappings = rootLevelDiscriminatorDeclaration.discriminator.mapping.orEmpty()
            val branchDeclarationsWithSubsetOfRootMappings = branchLevelDiscriminatorDeclarations
                .filter { !it.discriminator.mapping.isNullOrEmpty() }
                .filter { it.discriminator.propertyName == rootLevelDiscriminatorDeclaration.discriminator.propertyName }
                .filter { rootMappings.entries.containsAll(it.discriminator.mapping.orEmpty().entries) }
                .toSet()

            selectDiscriminatorFrom(
                listOf(rootLevelDiscriminatorDeclaration) + (branchLevelDiscriminatorDeclarations - branchDeclarationsWithSubsetOfRootMappings)
            )
        }
    }

    private fun validateDiscriminatorMappingValues(
        discriminator: OpenApiDiscriminator?,
        mappings: Map<String, String>,
        candidatePatterns: List<Pattern>,
        collectorContext: CollectorContext
    ): Map<String, String> {
        val propertyName = discriminator?.propertyName ?: return mappings
        val resolver = Resolver(newPatterns = patterns)
        val objectPatterns = candidatePatterns.map { resolvedHop(it, resolver) }.filterIsInstance<JSONObjectPattern>()

        return mappings.filter { (value, reference) ->
            val componentName = componentNameFromReference(reference)
            var isValid = true

            objectPatterns.filter { it.typeAlias == "($componentName)" }.forEach patternLoop@ { pattern ->
                if (propertyName !in pattern.pattern && "$propertyName?" !in pattern.pattern) {
                    val message =
                        """Discriminator property "$propertyName" is missing from schema "$componentName", targeted by mapping value "$value"."""
                    collectorContext.at("discriminator").at("mapping").at(value).record(
                        message = message,
                        ruleViolation = OpenApiLintViolations.MISSING_DISCRIMINATOR_PROPERTY,
                        fallbackHint = "Leaving schema \"$componentName\" without the \"$propertyName\" discriminator constraint."
                    )
                    isValid = false
                    return@patternLoop
                }

                val failure = when (
                    val result = pattern.updateWithDiscriminatorValue(
                        discriminatorPropertyName = propertyName,
                        discriminatorValue = value,
                        resolver = resolver
                    )
                ) {
                    is HasValue -> null
                    is HasFailure -> result.failure
                    is HasException -> result.toHasFailure().failure
                }
                if (failure != null) {
                    collectorContext.at("discriminator").at("mapping").at(value).record(
                        ruleViolation = OpenApiLintViolations.CONFLICTING_DISCRIMINATOR_MAPPING,
                        message = """Discriminator mapping value "$value" violates the schema for property "$propertyName" in "$componentName": ${failure.reportString()}"""
                    )
                    isValid = false
                }
            }

            isValid
        }
    }

    private fun discriminatorMappingsFrom(
        discriminator: OpenApiDiscriminator?,
        schemaList: List<Schema<Any>>,
        collectorContext: CollectorContext
    ): Map<String, String> {
        if (discriminator == null) return emptyMap()

        val explicitMappings = discriminator.mapping.orEmpty()
        val explicitlyMappedSchemas = explicitMappings.values.toSet()

        val implicitMappings = schemaList.impliedDiscriminatorMappings().filterValues { schemaRef ->
            schemaRef !in explicitlyMappedSchemas
        }

        val mappings = implicitMappings + explicitMappings
        validateMappings(mappings, collectorContext)

        return mappings
    }

    private fun validateMappings(mappings: Map<String, String>, collectorContext: CollectorContext) {
        val components = parsedOpenApi.components ?: Components()
        val schemas = components.schemas.orEmpty()
        mappings.forEach { (discriminatorValue, refPath) ->
            val componentName = extractComponentName(refPath, collectorContext)
            collectorContext.at("discriminator").at("mapping").at(discriminatorValue).requirePojo<Schema<*>?>(
                message = { "Failed to resolve reference to discriminator mapping $discriminatorValue" },
                fallbackHint = "Ignoring this discriminator mapping.",
                extract = { schemas[componentName] },
                createDefault = { null },
                ruleViolation = { OpenApiLintViolations.UNRESOLVED_REFERENCE }
            )
        }
    }

    private fun ensureAllObjectPatternsHaveAdditionalProperties(patterns: List<Pattern>): List<Pattern> {
        val resolver = Resolver(newPatterns = this@OpenApiSpecification.patterns)
        return patterns.map { pattern ->
            if (pattern is DeferredPattern && !resolver.hasPattern(pattern.pattern)) return@map pattern
            if (pattern !is PossibleJsonObjectPatternContainer) return@map pattern
            pattern.ensureAdditionalProperties(resolver)
        }
    }

    private data class ResolvedRef(val componentName: String, val resolvedSchema: Schema<*>, val referredSchema: Schema<*>, val collectorContext: CollectorContext)
    private fun resolveSchema(schema: Schema<*>, collectorContext: CollectorContext): ResolvedRef {
        val (componentName, referredSchema) = resolveReferenceToSchema(schema.`$ref`, collectorContext)
        val resolvedSchema = if (parsedOpenApi.specVersion == SpecVersion.V31) {
            mergeResolvedIfJsonSchema(referredSchema, schema)
        } else {
            referredSchema
        }

        collectorContext.checkPojo(
            value = schema,
            message = { $$"Schema has both $ref ($${schema.`$ref`}) and a type $${schema.type} defined" },
            fallbackHint = "Using the referenced schema and ignoring sibling properties including \"type\".",
            isValid = { parsedOpenApi.specVersion == SpecVersion.V31 || it.type == null },
            createDefault = { it },
            ruleViolation = { OpenApiLintViolations.REF_HAS_SIBLINGS },
            isWarning = true
        )

        return ResolvedRef(componentName, resolvedSchema, referredSchema, collectorContext.withPath("components").at("schemas").at(componentName))
    }

    private fun convertAndCacheResolvedRef(
        resolvedRef: ResolvedRef,
        typeStack: List<String>,
        patternName: String,
        build: (Schema<*>, List<String>, String, Boolean, CollectorContext) -> Pattern,
        collectorContext: CollectorContext
    ): Pattern {
        val cacheKey = if (resolvedRef.resolvedSchema != resolvedRef.referredSchema) {
            patternName.takeUnless(String::isBlank)
        } else {
            resolvedRef.componentName
        }

        if (cacheKey == null) return build(resolvedRef.resolvedSchema, typeStack, patternName, false, collectorContext)
        if (typeStack.contains(cacheKey)) return DeferredPattern("($cacheKey)")
        val refCollector = collectorContext.withPath("components/schemas/$cacheKey")
        val builtPattern = build(resolvedRef.resolvedSchema, typeStack.plus(cacheKey), cacheKey, false, refCollector)
        cacheComponentPattern(cacheKey, builtPattern)
        return DeferredPattern("($cacheKey)")
    }

    private fun handleReference(schema: Schema<*>, typeStack: List<String>, patternName: String, collectorContext: CollectorContext): Pattern {
        val resolvedRef = resolveSchema(schema, collectorContext)
        return convertAndCacheResolvedRef(
            resolvedRef = resolvedRef,
            typeStack = typeStack,
            patternName = patternName,
            collectorContext = collectorContext,
            build = ::toSpecmaticPattern
        )
    }

    private fun handleXmlReference(schema: Schema<*>, typeStack: List<String>, patternName: String?, collectorContext: CollectorContext): Pair<String, Pattern> {
        val resolvedRef = resolveSchema(schema, collectorContext)
        val nodeName = resolvedRef.resolvedSchema.xml?.name ?: patternName ?: resolvedRef.componentName
        val pattern = convertAndCacheResolvedRef(
            resolvedRef = resolvedRef,
            typeStack = typeStack,
            patternName = patternName.orEmpty(),
            collectorContext = collectorContext,
            build = { resolvedSchema, newTypeStack, componentName, _, refCollector ->
                toXMLPattern(resolvedSchema, componentName, newTypeStack, refCollector)
            }
        )

        return Pair(nodeName, pattern)
    }

    private fun exactPattern(value: Value, patterName: String): ExactValuePattern {
        return ExactValuePattern(pattern = value, typeAlias = patterName)
    }

    private fun stringPattern(schema: Schema<*>, patternName: String, collectorContext: CollectorContext, example: String? = null): StringPattern {
        val stringConstraints = StringConstraints(schema, patternName, collectorContext)
        return StringPattern.from(stringConstraints, schema.pattern, example, collectorContext)
    }

    private fun numberPattern(schema: Schema<*>, collectorContext: CollectorContext, isDoubleFormat: Boolean, example: String?) : NumberPattern {
        val minSource = if (schema.exclusiveMinimumValue != null) NumericBoundSource.EXCLUSIVE_MINIMUM else if (schema.minimum != null) NumericBoundSource.MINIMUM else null
        val maxSource = if (schema.exclusiveMaximumValue != null) NumericBoundSource.EXCLUSIVE_MAXIMUM else if (schema.maximum != null) NumericBoundSource.MAXIMUM else null
        return NumberConstraints(
            example = example,
            minSource = minSource,
            maxSource = maxSource,
            isDoubleFormat = isDoubleFormat,
            minimum = schema.exclusiveMinimumValue ?: schema.minimum,
            maximum = schema.exclusiveMaximumValue ?: schema.maximum,
            isBoundaryTestingEnabled = isBoundaryTestingEnabled(schema),
            isExclusiveMinimum = (schema.exclusiveMinimumValue != null) || (schema.exclusiveMinimum == true),
            isExclusiveMaximum = (schema.exclusiveMaximumValue != null) || (schema.exclusiveMaximum == true),
        ).toPattern(collectorContext)
    }

    private fun enumPattern(schema: Schema<*>, patternName: String, types: List<String>, collectorContext: CollectorContext, example: String? = null): EnumPattern {
        val enumDataTypes = types.sortedWith(compareBy { it == "string" }).map(::withPatternDelimiters)
        val converter: (Any) -> Value = { value ->
            enumDataTypes.firstNotNullOfOrNull {
                val pattern = builtInPatterns[it] ?: return@firstNotNullOfOrNull null
                runCatching { pattern.parse(value.toOpenApiExampleString(), Resolver()) }.getOrNull()
            } ?: run {
                logger.debug("Failed to convert enum value $value against provided list of types $enumDataTypes, defaulting to any scalar")
                parsedScalarValue(value.toOpenApiExampleString())
            }
        }

        val enumValuesPattern = toSpecmaticPattern(
            schema = SchemaUtils.modifyDeepCopySchema(schema) { it.apply { enum = null } },
            typeStack = emptyList(),
            collectorContext = CollectorContext()
        )

        return toEnum(
            schema = schema,
            pattern = enumValuesPattern,
            isNullable = schema.isNullable(),
            patternName = patternName,
            multiType = types.size > 1,
            collectorContext = collectorContext,
            toSpecmaticValue = converter
        ).withExample(example)
    }

    private fun isBoundaryTestingEnabled(schema: Schema<*>): Boolean {
        val extensions = schema.extensions.orEmpty()
        if (extensions.isEmpty()) return false

        val raw = extensions[X_SPECMATIC_HINT] ?: return false

        fun normalizeHintString(s: String): String = s.trim().lowercase()

        return when (raw) {
            is String -> raw
                .split(*HINT_VALUE_DELIMITERS)
                .map(::normalizeHintString)
                .any { it == HINT_BOUNDARY_TESTING_ENABLED }
            else -> false
        }
    }

    private fun toListExample(example: Any?): List<String?>? {
        if (example == null)
            return null

        if (example !is ArrayNode)
            return null

        return example.toList().flatMap {
            when {
                it.isNull -> listOf(null)
                it.isNumber -> listOf(it.numberValue().toString())
                it.isBoolean -> listOf(it.booleanValue().toString())
                it.isTextual -> listOf(it.textValue())
                else -> emptyList()
            }
        }
    }

    private fun combine(
        propertiesEntry: Map<String, Pattern>,
        propertiesAcc: Map<String, Pattern>
    ): Map<String, Pattern> {
        return propertiesEntry.entries.fold(propertiesAcc) { acc, propertyEntry ->
            val existingPropertyValue = acc[propertyEntry.key.withOptionalSuffix()]
                ?: acc[propertyEntry.key.withoutOptionalSuffix()]
            val newPropertyValue = existingPropertyValue?.let {
                restrictivePatternBetween(it, propertyEntry.value)
            } ?: propertyEntry.value
            val keyWithoutOptionality = withoutOptionality(propertyEntry.key)

            acc.minus(keyWithoutOptionality)
                .minus("$keyWithoutOptionality?")
                .plus(propertyEntry.key to newPropertyValue)
        }
    }

    private fun restrictivePatternBetween(pattern1: Pattern, pattern2: Pattern): Pattern {
        return if (pattern1 !is AnythingPattern && pattern2 is AnythingPattern)
            pattern1
        else
            pattern2
    }

    private fun String.withOptionalSuffix(): String {
        if(this.endsWith("?")) return this
        return "$this?"
    }

    private fun String.withoutOptionalSuffix(): String {
        if(this.endsWith("?")) return this.removeSuffix("?")
        return this
    }

    private fun <T : Pattern> cacheComponentPattern(componentName: String, pattern: T): T {
        if (componentName.isNotBlank() && pattern !is DeferredPattern) {
            val typeName = "(${componentName})"
            val prev = patterns[typeName]
            if (pattern != prev) {
                if (prev != null) {
                    logger.debug("Replacing cached component pattern. name=$componentName, prev=$prev, new=$pattern")
                }
                patterns[typeName] = pattern
            }
        }
        return pattern
    }

    private fun nullableEmptyObject(schema: Schema<*>): Boolean {
        return schema.isSchema(OBJECT_TYPE, nullable = true, multi = false)
    }

    private fun toXMLPattern(mediaType: MediaType, collectorContext: CollectorContext): Pattern {
        return toXMLPattern(mediaType.schema, typeStack = emptyList(), collectorContext = collectorContext.at("schema"))
    }

    private fun toXMLPattern(schema: Schema<*>, nodeNameFromProperty: String? = null, typeStack: List<String>, collectorContext: CollectorContext): Pattern {
        val name = schema.xml?.name ?: nodeNameFromProperty
        return when {
            schema.oneOf != null -> handleXMLSchemaOneOf(schema, name, typeStack, collectorContext)

            schema.isPrimitive() -> {
                name ?: throw ContractException("Could not determine name for an xml node")
                val primitivePattern = toSpecmaticPattern(schema, typeStack, collectorContext = collectorContext)
                XMLPattern(XMLTypeData(name, name, emptyMap(), listOf(primitivePattern)))
            }

            schema.isSchema(OBJECT_TYPE, multi = false) -> {
                if (schema.properties == null) {
                    throw ContractException("XML schema named $name does not have properties.")
                }

                val nodeProperties = schema.properties.filter { entry ->
                    entry.value.xml?.attribute != true
                }

                val nodes = nodeProperties.map { (propertyName: String, propertySchema) ->
                    val propertyContext = collectorContext.at(propertyName)
                    val type = toXMLPattern(propertySchema, propertyName, typeStack, propertyContext)
                    val optionalAttribute = if (propertyName !in (schema.required ?: emptyList<String>())) {
                        mapOf(OCCURS_ATTRIBUTE_NAME to ExactValuePattern(StringValue(OPTIONAL_ATTRIBUTE_VALUE)))
                    } else {
                        emptyMap()
                    }
                    type.withXMLAttributes(optionalAttribute)
                }

                val attributeProperties = schema.properties.filter { entry ->
                    entry.value.xml?.attribute == true
                }

                val attributes: Map<String, Pattern> = attributeProperties.map { (name, propertySchema) ->
                    val attributeContext = collectorContext.at(name)
                    val attributeName = if(name !in schema.required.orEmpty())
                        withOptionality(name)
                    else
                        name
                    attributeName to toSpecmaticPattern(propertySchema, emptyList(), collectorContext = attributeContext)
                }.toMap()

                name ?: throw ContractException("Could not determine name for an xml node")
                val namespaceAttributes: Map<String, ExactValuePattern> = if (schema.xml?.namespace != null && schema.xml?.prefix != null) {
                    val attributeName = "xmlns:${schema.xml?.prefix}"
                    val attributeValue = ExactValuePattern(StringValue(schema.xml.namespace))
                    mapOf(attributeName to attributeValue)
                } else {
                    emptyMap()
                }

                val xmlTypeData = XMLTypeData(name, realName(schema, name), namespaceAttributes.plus(attributes), nodes)
                XMLPattern(xmlTypeData)
            }

            schema.isSchema(ARRAY_TYPE, multi = false) -> {
                val repeatingSchema = schema.items
                val itemName = repeatingSchema.xml?.name ?: nodeNameFromProperty
                val itemsContext = collectorContext.at("items")
                val innerPattern = toXMLPattern(repeatingSchema, itemName, typeStack, itemsContext).let { repeatingType ->
                    repeatingType.withXMLAttributes(
                        mapOf(OCCURS_ATTRIBUTE_NAME to ExactValuePattern(StringValue(MULTIPLE_ATTRIBUTE_VALUE))),
                        overwriteExisting = true
                    )
                }

                if (schema.xml?.wrapped == true) {
                    val wrapperName = name ?: throw ContractException("Wrapped array must have a name")
                    XMLPattern(XMLTypeData(wrapperName, wrapperName, emptyMap(), listOf(innerPattern)))
                } else {
                    innerPattern
                }
            }

            else -> {
                if (schema.`$ref` == null) throw ContractException("Node not recognized as XML type: ${schema.type}")
                val (nodeName, deferredPattern) = handleXmlReference(schema = schema, typeStack = typeStack, patternName = name, collectorContext = collectorContext)
                val componentName = withoutPatternDelimiters(deferredPattern.typeAlias.orEmpty())
                XMLPattern(XMLTypeData(
                    nodeName,
                    nodeName,
                    mapOf(TYPE_ATTRIBUTE_NAME to ExactValuePattern(StringValue(componentName)))
                ))
            }
        }
    }

    private fun handleXMLSchemaOneOf(
        schema: Schema<*>,
        nodeName: String?,
        typeStack: List<String>,
        collectorContext: CollectorContext
    ): Pattern {
        val oneOfContext = collectorContext.at("oneOf")
        val candidatePatterns = schema.oneOf.withIndex().mapNotNull { (index, schema) ->
            val oneOfIndexContext = oneOfContext.at(index)
            if (nullableEmptyObject(schema)) return@mapNotNull null
            toXMLPattern(schema = schema, nodeNameFromProperty = nodeName, typeStack = typeStack, collectorContext = oneOfIndexContext)
        }

        val nullable = if (schema.oneOf.any { nullableEmptyObject(it) }) listOf(NullPattern) else emptyList()
        return AnyPattern(
            candidatePatterns.plus(nullable),
            typeAlias = nodeName?.let(::withPatternDelimiters),
            extensions = emptyMap()
        )
    }

    private fun Pattern.withXMLAttributes(attributes: Map<String, Pattern>, overwriteExisting: Boolean = false): Pattern {
        if (attributes.isEmpty()) return this

        return when (this) {
            is XMLPattern -> {
                val updatedAttributes = if (overwriteExisting)
                    pattern.attributes.plus(attributes)
                else
                    attributes.plus(pattern.attributes)

                copy(pattern = pattern.copy(attributes = updatedAttributes))
            }
            is AnyPattern -> copy(pattern = pattern.map { it.withXMLAttributes(attributes, overwriteExisting) })
            else -> this
        }
    }

    private fun realName(schema: Schema<*>, name: String): String = if (schema.xml?.prefix != null) {
        "${schema.xml?.prefix}:${name}"
    } else {
        name
    }

    private fun toJsonObjectPattern(schema: Schema<*>, patternName: String, typeStack: List<String>, collectorContext: CollectorContext): JSONObjectPattern {
        val requiredFields = schema.required.orEmpty()
        val schemaProperties = toSchemaProperties(schema, requiredFields, patternName, typeStack, collectorContext = collectorContext)
        val additionalProperties = additionalPropertiesFrom(schema, patternName, typeStack, collectorContext)
        val constraints = ObjectPropertyConstraints(schema, schemaProperties, additionalProperties, collectorContext)
        val jsonObjectPattern = toJSONObjectPattern(schemaProperties, if(patternName.isNotBlank()) "(${patternName})" else null).copy(
            minProperties = constraints.minProperties,
            maxProperties = constraints.maxProperties,
            additionalProperties = additionalProperties,
            extensions = schema.extensions.orEmpty()
        )
        val annotated = if (patternName.isNotBlank()) {
            annotateWithPropertyPointers(
                jsonObjectPattern,
                schema,
                "/components/schemas/${escapeJsonPointer(patternName)}"
            ) as JSONObjectPattern
        } else jsonObjectPattern
        return cacheComponentPattern(patternName, annotated)
    }

    private fun additionalPropertiesFrom(schema: Schema<*>, patternName: String, typeStack: List<String>, collectorContext: CollectorContext): AdditionalProperties {
        val schemaProperties = schema.properties.orEmpty()

        val additionalProperties = schema.extractAdditionalProperties() ?: return when {
            schemaProperties.isEmpty() -> AdditionalProperties.FreeForm
            else -> AdditionalProperties.NoAdditionalProperties
        }

        val additionalPropertiesContext = collectorContext.at("additionalProperties")
        return when (additionalProperties) {
            true -> AdditionalProperties.FreeForm
            false -> AdditionalProperties.NoAdditionalProperties
            is Schema<*> -> processAdditionalPropertiesSchema(additionalProperties, typeStack, additionalPropertiesContext)
            else -> throw ContractException(
                breadCrumb = "$patternName.additionalProperties",
                errorMessage = "Unrecognized type for additionalProperties: expected a boolean or a schema"
            )
        }
    }

    private fun processAdditionalPropertiesSchema(schema: Schema<*>, typeStack: List<String>, collectorContext: CollectorContext): AdditionalProperties {
        val parsedPattern = toSpecmaticPattern(schema, typeStack, collectorContext = collectorContext)
        return if (parsedPattern is AnythingPattern) AdditionalProperties.FreeForm
        else AdditionalProperties.PatternConstrained(parsedPattern)
    }

    private fun toSchemaProperties(
        schema: Schema<*>,
        requiredFields: List<String>,
        patternName: String,
        typeStack: List<String>,
        discriminatorDetails: DiscriminatorDetails = DiscriminatorDetails(),
        collectorContext: CollectorContext,
        requiredFieldPropertyNames: Set<String> = schema.properties.orEmpty().keys,
        implicitDiscriminatorProperty: String? = schema.discriminator?.propertyName
    ): Map<String, Pattern> {
        val propertiesContext = collectorContext.at("properties")
        val fixedRequiredFields = requiredFields.map { field ->
            collectorContext.at("required").check<String?>(value = field, isValid = { requiredFieldPropertyNames.contains(field) })
            .message { "Required property \"$field\" is not defined in properties" }
            .orUse("Ignoring the missing \"$field\" requirement.") { null }
            .build(isWarning = true)
        }

        return schema.properties.orEmpty().map { (propertyName, propertyType) ->
            val propertyContext = propertiesContext.at(propertyName)
            val propertyPattern = toSpecmaticPattern(
                schema = propertyType,
                typeStack = typeStack,
                collectorContext = propertyContext
            )
            val discriminatorPattern = when {
                discriminatorDetails.hasValueForKey(propertyName) -> discriminatorDetails.valueFor(propertyName)
                implicitDiscriminatorProperty == propertyName -> ExactValuePattern(StringValue(patternName), discriminator = true)
                else -> null
            }

            if (discriminatorPattern != null) {
                val resolver = Resolver(newPatterns = patterns)
                val discriminatorValue = discriminatorPattern.generate(resolver)
                val matchResult = propertyPattern.matches(discriminatorValue, resolver)
                if (matchResult.isSuccess())
                    return@map propertyName to discriminatorPattern
                else if (discriminatorDetails.hasValueForKey(propertyName)) {
                    val message =
                        """Discriminator value ${discriminatorValue.displayableValue()} violates the schema for property "$propertyName": ${matchResult.reportString()}."""
                    propertyContext.record(
                        ruleViolation = OpenApiLintViolations.CONFLICTING_DISCRIMINATOR_MAPPING,
                        message = message,
                        fallbackHint = "Keeping the declared schema for property \"$propertyName\" instead of forcing discriminator value ${discriminatorValue.displayableValue()}."
                    )
                }
            }

            val optional = !fixedRequiredFields.contains(propertyName)
            toSpecmaticParamName(optional, propertyName) to propertyPattern
        }.toMap()
    }

    private fun toEnum(schema: Schema<*>, pattern: Pattern, isNullable: Boolean, patternName: String, multiType: Boolean = false, collectorContext: CollectorContext, toSpecmaticValue: (Any) -> Value): EnumPattern {
        val specmaticValues = schema.enum.map { enumValue ->
            when (enumValue) {
                null -> NullValue
                else -> toSpecmaticValue(enumValue)
            }
        }

        if (parsedOpenApi.specVersion != SpecVersion.V31 && NullValue in specmaticValues && !isNullable && specmaticValues.size != 1) {
            collectorContext.at("enum").record(
                message = """
                Failed to parse enum. One or more enum values were parsed as null
                This often happens in OpenAPI 3.0.x when enum values have mixed or invalid types and the parser implicitly coerces those values to null
                Please check the enum schema and entries or mark then schema as nullable if this was intentional
                """.trimIndent(),
                ruleViolation = OpenApiLintViolations.OAS30_ENUM_NULL_COERCION
            )
        }

        return EnumPattern.from(
            values = specmaticValues,
            pattern = pattern,
            isNullable = isNullable,
            isMultiType = multiType,
            typeAlias = patternName,
            collectorContext = collectorContext,
        ).also {
            cacheComponentPattern(patternName, it)
        }
    }

    private fun resolveReferenceToSchema(component: String, collectorContext: CollectorContext): Pair<String, Schema<*>> {
        val componentName = extractComponentName(component, collectorContext)
        val components = parsedOpenApi.components ?: Components()
        val schemas = components.schemas.orEmpty()
        return componentName to collectorContext.at($$"$ref").requirePojo(
            message = { "Failed to resolve reference to schema $componentName" },
            fallbackHint = "Accepting any value.",
            extract = { schemas[componentName] },
            createDefault = { Schema<Any>().also { it.properties = emptyMap() } },
            ruleViolation = { OpenApiLintViolations.UNRESOLVED_REFERENCE }
        )
    }

    private fun resolveReferenceToRequestBody(component: String, collectorContext: CollectorContext): Pair<RequestBody, CollectorContext> {
        val componentName = extractComponentName(component, collectorContext)
        val hasRefedOutBody = parsedOpenApi.components?.requestBodies?.contains(componentName) == true
        return Pair(
            first = collectorContext.at($$"$ref").requirePojo(
                message = { "Failed to resolve reference to requestBodies $componentName" },
                fallbackHint = "Treating the request body as empty.",
                ruleViolation = { OpenApiLintViolations.UNRESOLVED_REFERENCE },
                extract = { parsedOpenApi.components?.requestBodies?.get(componentName) },
                createDefault = { RequestBody() }
            ),
            second = if (hasRefedOutBody) {
                collectorContext.withPath("components").at("requestBodies").at(componentName)
            } else {
                collectorContext
            }
        )
    }

    private fun extractComponentName(component: String, collectorContext: CollectorContext): String {
        if (!component.startsWith("#")) {
            val refContext = collectorContext.at($$"$ref")
            val componentPath = component.substringAfterLast("#")
            val filePath = component.substringBeforeLast("#")
            refContext.record(
                message = "Could not dereference $component. Either the file $filePath does not exist, or $componentPath is missing from it",
                ruleViolation = OpenApiLintViolations.UNRESOLVED_REFERENCE
            )
        }

        return componentNameFromReference(component)
    }

    private fun componentNameFromReference(component: String) = component.substringAfterLast("/")

    private fun toSpecmaticQueryParam(
        parameters: List<Parameter>,
        collectorContext: CollectorContext,
        extensibleQueryParams: Boolean,
        parameterPointers: Map<String, String> = emptyMap()
    ): HttpQueryParamPattern {
        val queryParameters = parameters.safeFilter<QueryParameter>(collectorContext)
        val parsedQueryParameters = queryParameters.map { toQueryParameterParseResult(it, parameterPointers) }
        val queryPatternEntries = parsedQueryParameters.flatMap(QueryParameterParseResult::entries)
        val nestedObjectQueryParams = parsedQueryParameters.mapNotNull(QueryParameterParseResult::nestedObjectQueryParam)
        val collisionEntries = parsedQueryParameters.flatMap { it.entries + it.nestedObjectPropertyEntries }
        val collisionResolution = resolveQueryParameterCollisions(
            entries = queryPatternEntries,
            collisionEntries = collisionEntries,
            formExplodedObjectQueryParams = parsedQueryParameters.mapNotNull(QueryParameterParseResult::formExplodedObjectQueryParam),
            nestedObjectQueryParams = nestedObjectQueryParams,
            patterns = patterns
        )

        val queryPattern: Map<String, Pattern> = collisionResolution.effectiveEntries.associate { it.key to it.pattern }
        val queryParameterPointers = parameterPointers + collisionResolution.effectiveEntries.mapNotNull { entry ->
            entry.pointer?.let { pointer -> entry.wireKey to pointer }
        }

        val additionalProperties = additionalPropertiesInQueryParam(parsedQueryParameters)
        return HttpQueryParamPattern(
            queryPattern,
            additionalProperties,
            extensibleQueryParams = extensibleQueryParams,
            formExplodedObjectQueryParams = collisionResolution.formExplodedObjectQueryParams,
            nestedObjectQueryParams = collisionResolution.nestedObjectQueryParams,
            parameterPointers = queryParameterPointers,
            collisionGroupsByWireKey = collisionResolution.collisionGroupsByWireKey
        )
    }

    private data class QueryParameterParseResult(
        val entries: List<QueryParameterPatternEntry>,
        val formExplodedObjectQueryParam: FormExplodedObjectQueryParam? = null,
        val nestedObjectQueryParam: NestedObjectQueryParam? = null,
        val nestedObjectPropertyEntries: List<QueryParameterPatternEntry> = emptyList(),
        val additionalProperties: Pattern? = null
    )

    private fun toQueryParameterParseResult(queryParamWithContext: ParameterWithContext<QueryParameter>, parameterPointers: Map<String, String>): QueryParameterParseResult {
        val parameter = queryParamWithContext.parameter
        logger.debug("Processing query parameter ${parameter.name}")
        val queryParamContext = queryParamWithContext.collectorContext
        val (resolvedSchema, paramContext) = resolveSchemaIfRefElseAtSchema(parameter.schema, collectorContext = queryParamContext)

        return if (resolvedSchema.isSchema(OBJECT_TYPE)) {
            toFormExplodedObjectQueryParameterParseResult(parameter, resolvedSchema, paramContext, queryParamContext, parameterPointers[parameter.name])
        } else {
            val specmaticPattern = toQueryParameterPattern(
                parameterName = parameter.name,
                schema = parameter.schema,
                resolvedSchema = resolvedSchema,
                resolvedSchemaContext = paramContext,
                schemaContext = queryParamContext.at("schema")
            )
            val queryParamKey = if (parameter.required == true) parameter.name else "${parameter.name}?"
            QueryParameterParseResult(
                entries = listOf(
                    QueryParameterPatternEntry(
                        key = queryParamKey,
                        wireKey = parameter.name,
                        pattern = specmaticPattern,
                        source = QueryParameterPatternSource(parameter.name),
                        collectorContext = queryParamContext,
                        pointer = parameterPointers[parameter.name]?.let { "$it/name" }
                    )
                )
            )
        }
    }

    private fun toFormExplodedObjectQueryParameterParseResult(
        parameter: QueryParameter,
        resolvedSchema: Schema<*>,
        schemaContext: CollectorContext,
        parameterContext: CollectorContext,
        parameterPointer: String?
    ): QueryParameterParseResult {
        if (!parameter.isFormExploded()) {
            parameterContext.at("schema").record(
                message = "Query parameter ${parameter.name} is an object, and only style form with explode true is supported",
                ruleViolation = OpenApiLintViolations.UNSUPPORTED_FEATURE,
                isWarning = true
            )
            return QueryParameterParseResult(emptyList())
        }

        val requiredProperties = resolvedSchema.required.orEmpty().toSet()
        val schemaProperties = resolvedSchema.properties.orEmpty()
        val schemaPointer = parameterPointer?.let {
            sourcePointerForRefUseSite("$it/schema", parameter.schema?.`$ref`)
        }
        val nestedObjectQueryParam = nestedObjectQueryParam(
            parameter = parameter,
            resolvedSchema = resolvedSchema,
            parameterContext = parameterContext,
            resolveSchemaReference = { ref, context ->
                resolveReferenceToSchema(ref, context).second
            },
            resolveExample = ::resolveExample
        )

        if (nestedObjectQueryParam != null) {
            val optional = parameter.required != true
            return QueryParameterParseResult(
                entries = listOf(
                    QueryParameterPatternEntry(
                        key = toSpecmaticParamName(optional, parameter.name),
                        wireKey = parameter.name,
                        pattern = toQueryParameterPattern(
                            parameterName = parameter.name,
                            schema = parameter.schema,
                            resolvedSchema = resolvedSchema,
                            resolvedSchemaContext = schemaContext,
                            schemaContext = parameterContext.at("schema")
                        ),
                        source = QueryParameterPatternSource(parameter.name),
                        collectorContext = parameterContext,
                        pointer = parameterPointer?.let { "$it/name" }
                    )
                ),
                nestedObjectQueryParam = nestedObjectQueryParam,
                nestedObjectPropertyEntries = nestedObjectRootPropertyEntries(
                    parameter = parameter,
                    resolvedSchema = resolvedSchema,
                    schemaContext = schemaContext,
                    nestedObjectQueryParam = nestedObjectQueryParam,
                    schemaPointer = schemaPointer
                ),
                additionalProperties = additionalPropertiesInQueryParam(resolvedSchema, schemaContext)
            )
        }

        if (parameter.required == true && requiredProperties.isEmpty()) {
            parameterContext.at("required").record(
                message = "Query parameter ${parameter.name} is a required form-exploded object, but its schema does not define any required properties. Since form-exploded object parameters are represented by their properties, no property is made mandatory.",
                ruleViolation = OpenApiLintViolations.REQUIRED_QUERY_OBJECT_CONFLICT,
                isWarning = true
            )
        }

        val entries = schemaProperties.map { (propertyName, propertySchema) ->
            val propertyContext = schemaContext.at("properties").at(propertyName)
            val (resolvedPropertySchema, resolvedPropertyContext) = resolveSchemaIfRefElseAtSchema(
                schema = propertySchema,
                collectorContext = propertyContext
            )
            val optional = parameter.required != true || propertyName !in requiredProperties
            QueryParameterPatternEntry(
                key = toSpecmaticParamName(optional, propertyName),
                wireKey = propertyName,
                pattern = toQueryParameterPattern(
                    parameterName = propertyName,
                    schema = propertySchema,
                    resolvedSchema = resolvedPropertySchema,
                    resolvedSchemaContext = resolvedPropertyContext,
                    schemaContext = propertyContext
                ),
                source = QueryParameterPatternSource(parameter.name, propertyName),
                collectorContext = propertyContext,
                pointer = schemaPointer?.let { "$it/properties/${escapeJsonPointer(propertyName)}" }
            )
        }

        return QueryParameterParseResult(
            entries = entries,
            formExplodedObjectQueryParam = FormExplodedObjectQueryParam(
                parameterName = parameter.name,
                required = parameter.required == true,
                propertyKeys = schemaProperties.keys,
                requiredPropertyKeys = requiredProperties
            ),
            additionalProperties = additionalPropertiesInQueryParam(resolvedSchema, schemaContext)
        )
    }

    private fun QueryParameter.isFormExploded(): Boolean {
        return (style == null || style == Parameter.StyleEnum.FORM) && explode != false
    }

    internal fun toQueryParameterPattern(
        parameterName: String,
        schema: Schema<*>,
        resolvedSchema: Schema<*>,
        resolvedSchemaContext: CollectorContext,
        schemaContext: CollectorContext
    ): Pattern {
        return if (resolvedSchema.isSchema(ARRAY_TYPE)) {
            val itemsSchema = resolvedSchemaContext.requirePojo(
                extract = { resolvedSchema.items },
                createDefault = { Schema<Any>() },
                message = { "No items schema defined for array schema" },
                fallbackHint = "Treating array items as accepting any value.",
                ruleViolation = { OpenApiLintViolations.MISSING_SCHEMA }
            )
            QueryParameterArrayPattern(
                listOf(toSpecmaticPattern(schema = itemsSchema, typeStack = emptyList(), collectorContext = resolvedSchemaContext.at("items"))),
                parameterName
            )
        } else {
            QueryParameterScalarPattern(toSpecmaticPattern(schema = schema, typeStack = emptyList(), collectorContext = schemaContext))
        }
    }

    private fun additionalPropertiesInQueryParam(parsedQueryParameters: List<QueryParameterParseResult>): Pattern? {
        val additionalProperties = parsedQueryParameters.mapNotNull(QueryParameterParseResult::additionalProperties).distinct()
        return when {
            additionalProperties.isEmpty() -> null
            additionalProperties.any { it is AnythingPattern } -> AnythingPattern
            additionalProperties.size == 1 -> additionalProperties.single()
            else -> AnyPattern(additionalProperties, extensions = emptyMap())
        }
    }

    private fun additionalPropertiesInQueryParam(schema: Schema<*>, collectorContext: CollectorContext): Pattern? {
        val additionalProperties = schema.extractAdditionalProperties() ?: return null

        val additionalPropContext = collectorContext.at("additionalProperties")
        return when (additionalProperties) {
            true -> AnythingPattern
            is Schema<*> -> toSpecmaticPattern(additionalProperties, emptyList(), collectorContext = additionalPropContext)
            else -> null
        }
    }

    private fun toSpecmaticPathParam(openApiPath: String, parameters: List<Parameter>, otherPathPatterns: Collection<HttpPathPattern> = emptyList(), collectorContext: CollectorContext, parameterPointers: Map<String, String> = emptyMap()): HttpPathPattern {
        val pathParamMap = parameters
            .safeFilter<PathParameter>(collectorContext)
            .associateBy { parameterWithContext -> parameterWithContext.parameter.name }

        val parameterContext = collectorContext.at("parameters")
        val pathPattern = openApiPathTokenizer.tokenize(openApiPath).map { pathSegment ->
            logger.debug("Processing path segment $pathSegment")
            if (pathSegment.type == SegmentType.TEXT) {
                return@map URLPathSegmentPattern(ExactValuePattern(StringValue(pathSegment.token)))
            }

            val paramName = pathSegment.token
            val resolvedPathParameter = pathParamMap[paramName]
            val pathParamContext = resolvedPathParameter?.collectorContext ?: parameterContext

            val parameter = pathParamContext.requirePojo(
                message = { "Expected path parameter with name $paramName is missing" },
                fallbackHint = "Accepting any value for this parameter.",
                extract = { resolvedPathParameter?.parameter },
                ruleViolation = { OpenApiLintViolations.PATH_PARAMETER_MISSING },
                createDefault = {
                    PathParameter().apply {
                        `in` = "path"
                        name = paramName
                        schema = Schema<Any>()
                        required = true
                    }
                }
            )

            URLPathSegmentPattern(
                key = paramName,
                pattern = toSpecmaticPattern(parameter.schema, typeStack = emptyList(), collectorContext = pathParamContext.at("schema")),
            )
        }

        val specmaticPath = toSpecmaticFormattedPathString(parameters, openApiPath)
        return HttpPathPattern(pathPattern, specmaticPath, otherPathPatterns, parameterPointers)
    }

    private fun toSpecmaticFormattedPathString(parameters: List<Parameter>, openApiPath: String): String {
        val throwAwayCollectorContext = CollectorContext()
        return parameters.safeFilter<PathParameter>(throwAwayCollectorContext).map { it.parameter }.foldRight(openApiPath) { it, specmaticPath ->
            val pattern = if (it.schema.enum != null) StringPattern("") else toSpecmaticPattern(it.schema, emptyList(), collectorContext = throwAwayCollectorContext)
            specmaticPath.replace("{${it.name}}", "(${it.name}:${pattern.typeName})")
        }
    }

    private fun openApiOperations(pathItem: PathItem): Map<String, Operation> {
        return linkedMapOf<String, Operation?>(
            "POST" to pathItem.post,
            "GET" to pathItem.get,
            "PATCH" to pathItem.patch,
            "PUT" to pathItem.put,
            "DELETE" to pathItem.delete,
            "HEAD" to pathItem.head,
            "OPTIONS" to pathItem.options,
            "TRACE" to pathItem.trace
        ).filter { (_, value) -> value != null }.map { (key, value) -> key to value!! }.toMap()
    }

    private fun Schema<*>.toSpecmaticPattern(patternName: String, typeStack: List<String>, collectorContext: CollectorContext): Pattern = runCatching {
        if (this.`$ref` != null) return@runCatching handleReference(this, typeStack, patternName, collectorContext)
        if (this.allOf != null) return@runCatching handleAllOf(this, typeStack, patternName, collectorContext)
        if (this.oneOf != null) return@runCatching handleOneOf(this, typeStack, patternName, collectorContext)
        if (this.anyOf != null) return@runCatching handleAnyOf(this, typeStack, patternName, collectorContext)

        val thisExtensions = this.extensions.orEmpty()
        if (this.const != null || thisExtensions[X_CONST_EXPLICIT]?.toString().toBoolean()) {
            return@runCatching exactPattern(toValue(this.const), patternName)
        }

        val example = extractFirstExampleAsString()
        val declaredTypes = types ?: setOfNotNull(type)
        val effectiveTypes = declaredTypes.filter { it != NULL_TYPE }

        if (enum != null) return@runCatching enumPattern(this, patternName, declaredTypes.toList(), collectorContext, example)
        if (effectiveTypes.size > 1) return@runCatching handleMultiType(this, collectorContext, typeStack, patternName, declaredTypes.toList(), example)

        return@runCatching when (effectiveTypes.firstOrNull()) {
            // Primitives
            "string" -> when (this.format) {
                "email" -> EmailPattern(example = example)
                "password" -> StringPattern(example = example)
                "uuid" -> UUIDPattern
                "date" -> DatePattern
                "date-time" -> DateTimePattern
                "binary" -> BinaryPattern()
                "byte" -> Base64StringPattern()
                else -> stringPattern(this, patternName = patternName, collectorContext = collectorContext, example = example)
            }
            "integer" -> numberPattern(this, collectorContext = collectorContext, isDoubleFormat = false, example = example)
            "number" -> numberPattern(this, collectorContext = collectorContext, isDoubleFormat = true, example = example)
            "boolean" -> BooleanPattern(example = example)

            // Structural
            "array" -> if (this.xml?.name != null) {
                toXMLPattern(this, typeStack = typeStack, collectorContext = collectorContext)
            } else {
                val itemsSchema = collectorContext.requirePojo(
                    message = { "No items schema defined for array schema" },
                    fallbackHint = "Treating array items as accepting any value.",
                    ruleViolation = { OpenApiLintViolations.MISSING_SCHEMA },
                    extract = { this.items },
                    createDefault = { Schema<Any>() }
                )
                val listPattern = ListPattern(
                    pattern = toSpecmaticPattern(itemsSchema, typeStack, collectorContext = collectorContext.at("items")),
                    example = toListExample(this.extractFirstExampleAsJsonNode()),
                )
                if (patternName.isNotBlank())
                    annotateListPattern(listPattern, this, "/components/schemas/${escapeJsonPointer(patternName)}")
                else listPattern
            }

            "object" -> if (this.xml?.name != null) {
                toXMLPattern(this, typeStack = typeStack, collectorContext = collectorContext)
            } else {
                toJsonObjectPattern(this, patternName, typeStack, collectorContext)
            }

            else -> unknownSchemaToSpecmaticPattern(this, patternName, typeStack, collectorContext)
        }
    }.getOrElse { e ->
        val schemaLabel = patternName.takeIf(String::isNotBlank)?.let { " \"$it\"" }.orEmpty()
        val targetSchema = patternName.takeIf(String::isNotBlank)?.let { "schema \"$it\"" } ?: "this schema"
        collectorContext.recordException(
            message = "Could not parse schema$schemaLabel",
            exception = e,
            fallbackHint = "Accepting any value instead of validating against $targetSchema."
        )
        AnythingPattern
    }

    private fun unknownSchemaToSpecmaticPattern(schema: Schema<*>, patternName: String, typeStack: List<String>, collectorContext: CollectorContext): Pattern {
        val hasNoPropertiesOrRef = schema.additionalProperties == null && schema.`$ref` == null
        if (schema.isNullable() && hasNoPropertiesOrRef) return NullPattern

        val hasProperties = !schema.properties.isNullOrEmpty()
        val hasAdditionalProps = schema.additionalProperties != null && schema.additionalProperties != false
        if (hasProperties || hasAdditionalProps) return toJsonObjectPattern(schema, patternName, typeStack, collectorContext)

        val declaredTypes = schema.types ?: setOfNotNull(schema.type)
        return collectorContext
            .check(AnythingPattern, isValid = { declaredTypes.isEmpty() })
            .violation { OpenApiLintViolations.SCHEMA_UNCLEAR }
            .message { "Schema is unclear" }
            .orUse("Accepting any value.") { AnythingPattern }
            .build(isWarning = true)
    }

    private fun Schema<*>.extractFirstExampleAsString(): String? {
        val example = this.examples?.firstNotNullOfOrNull { it } ?: this.example ?: return null
        return example.let(::toValue).let(Value::toUnformattedString)
    }

    private fun Schema<*>.extractAdditionalProperties(): Any? {
        val additionalProperties = this.additionalProperties
        return if (additionalProperties is Schema<*> && additionalProperties.booleanSchemaValue != null) {
            additionalProperties.booleanSchemaValue
        } else {
            additionalProperties
        }
    }

    private fun Schema<*>.extractFirstExampleAsJsonNode(): JsonNode? {
        val example = this.examples?.firstOrNull() ?: this.example
        return jsonMapper.valueToTree(example)
    }

    private fun Schema<*>.isNullable(): Boolean {
        if (this.nullable != null) return this.nullable
        return (this.types ?: setOfNotNull(this.type)).contains(NULL_TYPE)
    }

    private fun Schema<*>.defaultMultiPartContentType(): String {
        val effectiveType = (types ?: setOfNotNull(type)).firstOrNull { it != NULL_TYPE }
        return when (effectiveType) {
            null -> "application/octet-stream"
            "string" -> when {
                parsedOpenApi.specVersion == SpecVersion.V31 && contentEncoding != null -> "application/octet-stream"
                parsedOpenApi.specVersion != SpecVersion.V31 && (format == "binary" || format == "byte") -> "application/octet-stream"
                else -> "text/plain"
            }
            "number", "integer", "boolean" -> "text/plain"
            "object" -> "application/json"
            "array" -> items?.defaultMultiPartContentType() ?: "application/octet-stream"
            else -> "application/octet-stream"
        }
    }

    private fun Schema<*>.isPrimitive(): Boolean {
        val meta = schemaMeta()
        return meta.effectiveTypes.isNotEmpty() && meta.effectiveTypes.all {
            it == "string" || it == "number" || it == "integer" || it == "boolean"
        }
    }

    private fun Schema<*>.isSchema(type: String, nullable: Boolean? = null, multi: Boolean? = null): Boolean {
        val meta = schemaMeta()
        if (nullable != null && nullable != meta.isNullable) return false
        if (multi != null && multi != meta.isMulti) return false
        return type in meta.effectiveTypes
    }

    private data class SchemaMeta(val isNullable: Boolean, val isMulti: Boolean, val effectiveTypes: List<String>)
    private fun Schema<*>.schemaMeta(): SchemaMeta {
        val declared = types ?: setOfNotNull(this.type)
        val isNullable = this.nullable == true || NULL_TYPE in declared
        val effectiveTypes = declared.filterNot { it == NULL_TYPE }
        val isMulti = effectiveTypes.size > 1
        return SchemaMeta(isNullable, isMulti, effectiveTypes)
    }

    private fun resolveParameter(parameter: Parameter, collectorContext: CollectorContext): Pair<Parameter, CollectorContext> {
        if (parameter.`$ref` == null) return Pair(parameter, collectorContext)
        val parameterComponentName = extractComponentName(parameter.`$ref`, collectorContext)
        val hasReusableParameter = parsedOpenApi.components?.parameters?.contains(parameterComponentName) == true

        val resolvedParameter = collectorContext.at($$"$ref").requirePojo(
            message = { "Parameter reference '${parameter.`$ref`}' could not be resolved" },
            fallbackHint = "Keeping the parameter as declared without resolving its ${'$'}ref.",
            extract = { parsedOpenApi.components?.parameters?.get(parameterComponentName) },
            ruleViolation = { OpenApiLintViolations.UNRESOLVED_REFERENCE },
            createDefault = { parameter }
        )

        val parameterContext = if (hasReusableParameter) {
            collectorContext.withPath("components").at("parameters").at(parameterComponentName)
        } else {
            collectorContext
        }

        return Pair(resolvedParameter, parameterContext)
    }

    private inline fun <reified T: Parameter> List<Parameter>.safeFilter(collectorContext: CollectorContext): List<ParameterWithContext<T>> {
        val parameterContext = collectorContext.at("parameters")
        return this.mapIndexedNotNull { index, parameter ->
            val itemContext = parameterContext.at(index)
            val (resolvedParameter, resolvedParameterContext) = resolveParameter(parameter, itemContext)
            if (resolvedParameter !is T) return@mapIndexedNotNull null

            val validNameParam = resolvedParameterContext.check<T?>(resolvedParameter) { it?.name != null }
                .violation { OpenApiLintViolations.INVALID_PARAMETER_DEFINITION }
                .message { "Parameter has no name defined" }
                .orUse("Ignoring this parameter.") { null }
                .build() ?: return@mapIndexedNotNull null

            val schemaEnsuredParameter = resolvedParameterContext.check(value = validNameParam) { it.schema != null }
                .violation { OpenApiLintViolations.INVALID_PARAMETER_DEFINITION }
                .message { "Parameter has no schema defined" }
                .orUse("Accepting any value for this parameter.") { validNameParam.apply { schema = Schema<Any>() } }
                .build()

            val itemsSchemaEnsuredParameter = resolvedParameterContext.at("schema").check(value = schemaEnsuredParameter) { !it.schema.isSchema("array") || it.schema.items != null }
                .violation { OpenApiLintViolations.INVALID_PARAMETER_DEFINITION }
                .message { "Array Parameter has no items schema defined" }
                .orUse("Treating array items as accepting any value.") { schemaEnsuredParameter.apply { schema.apply { items = Schema<Any>() } } }
                .build()

            ParameterWithContext(itemsSchemaEnsuredParameter, resolvedParameterContext)
        }
    }

    private fun <T> CollectorContext.requirePojo(
        extract: () -> T?,
        createDefault: () -> T,
        message: () -> String,
        fallbackHint: String,
        ruleViolation: () -> RuleViolation? = { null },
        isWarning: Boolean = false
    ): T {
        val parameter = runCatching { extract() }.getOrElse { e ->
            this.recordException(
                message = "Failed to read this OpenAPI definition",
                exception = e,
                fallbackHint = "Treating this definition as missing."
            )
            null
        }
        return this.checkOptional(value = parameter, isValid = { parameter != null })
            .violation(ruleViolation)
            .message(message)
            .orUse(fallbackHint) { createDefault() }
            .build(isWarning)
    }

    private fun <T> CollectorContext.checkPojo(
        value: T,
        isValid: (T) -> Boolean,
        createDefault: (T) -> T,
        message: () -> String,
        fallbackHint: String,
        ruleViolation: () -> RuleViolation? = { null },
        isWarning: Boolean = false
    ): T {
        return this.check(value = value, isValid = { isValid(it) })
            .violation(ruleViolation)
            .message(message)
            .orUse(fallbackHint) { createDefault(value) }
            .build(isWarning)
    }
}

private fun Pattern.isUnconstrainedStringPattern(): Boolean {
    return this is StringPattern && this.minLength == null && this.maxLength == null && this.regex == null
}

private fun Pattern.isConstrainedStringOrEnumPattern(): Boolean {
    return when (this) {
        is EnumPattern -> true
        is StringPattern -> this.minLength != null || this.maxLength != null || this.regex != null
        is ExactValuePattern -> this.pattern is StringValue
        else -> false
    }
}
