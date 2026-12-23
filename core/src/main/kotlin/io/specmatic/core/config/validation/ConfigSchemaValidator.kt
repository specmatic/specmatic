package io.specmatic.core.config.validation

import com.fasterxml.jackson.databind.JsonNode
import com.networknt.schema.OutputFormat
import com.networknt.schema.Schema
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SchemaRegistryConfig
import com.networknt.schema.SpecificationVersion
import com.networknt.schema.output.OutputUnit
import com.networknt.schema.path.NodePath
import com.networknt.schema.path.PathType
import io.specmatic.core.config.SpecmaticConfigVersion
import io.specmatic.core.config.objectMapper

enum class ConfigSchemaOutputFormat {
    LIST,
    HIERARCHICAL,
}

// TODO: Split the configuration schemas into core and other-protocol schemas,
// while still ensuring consistent validation and diagnostic reporting across both.
class ConfigSchemaValidator {
    private val schemas = SpecmaticConfigVersion.entries
        .filter { it != SpecmaticConfigVersion.VERSION_1 }
        .associateWith { version -> loadSchema(version) }

    fun validate(
        version: SpecmaticConfigVersion,
        tree: JsonNode,
        outputFormat: ConfigSchemaOutputFormat = ConfigSchemaOutputFormat.HIERARCHICAL,
    ): List<ConfigValidationOutput> {
        return validate(
            tree = tree,
            outputFormat = outputFormat,
            schema = schemas.getValue(version),
            rootSchema = schemas.getValue(version),
        )
    }

    fun validateDefinition(
        version: SpecmaticConfigVersion,
        tree: JsonNode,
        definitionName: String,
        outputFormat: ConfigSchemaOutputFormat = ConfigSchemaOutputFormat.HIERARCHICAL,
    ): List<ConfigValidationOutput> {
        val rootSchema = schemas.getValue(version)
        val definition = rootSchema.getRefSchema(
            /* fragment = */ NodePath(PathType.JSON_POINTER)
                .append("definitions")
                .append(definitionName),
        )

        return validate(rootSchema, definition, tree, outputFormat)
    }

    private fun validate(
        rootSchema: Schema,
        schema: Schema,
        tree: JsonNode,
        outputFormat: ConfigSchemaOutputFormat,
    ): List<ConfigValidationOutput> {
        val output = schema.validate(tree, outputFormat.networkOutputFormat)
        val details = output.details.orEmpty()
        return when {
            output.isValid -> emptyList()
            details.isNotEmpty() -> details.map { toStandardOutput(it, rootSchema) }
            else -> listOf(toStandardOutput(output, rootSchema))
        }
    }

    private fun loadSchema(version: SpecmaticConfigVersion): Schema {
        val resource = when (version) {
            SpecmaticConfigVersion.VERSION_2 -> "/config-validation/config-v2-resolved.schema.json"
            SpecmaticConfigVersion.VERSION_3 -> "/config-validation/config-v3-resolved.schema.json"
            SpecmaticConfigVersion.VERSION_1 -> error("V1 schema is intentionally out of scope")
        }

        val schemaNode = ConfigSchemaValidator::class.java.getResourceAsStream(resource)
            ?.use { objectMapper.readTree(it) }
            ?: error("Unable to load internal config schema: $resource")

        val registryConfig = SchemaRegistryConfig.builder()
            .errorMessageKeyword("errorMessage")
            .pathType(PathType.JSON_POINTER)
            .formatAssertionsEnabled(true)
            .cacheRefs(true)
            .build()

        val registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12) { builder ->
            builder.schemaRegistryConfig(registryConfig)
        }

        return registry.getSchema(SchemaLocation.of("urn:specmatic:config:v${version.value}"), schemaNode)
    }

    private fun toStandardOutput(output: OutputUnit, schema: Schema): ConfigValidationOutput {
        val messages = output.errors.orEmpty().values.map(Any?::toString)
        return ConfigValidationOutput(
            valid = output.isValid,
            severity = ConfigValidationSeverity.ERROR,
            metadata = metadata(output, schema),
            keywordLocation = outputPath(output.evaluationPath),
            instanceLocation = outputPath(output.instanceLocation),
            details = output.details.orEmpty().map { toStandardOutput(it, schema) },
            error = messages.takeIf { it.isNotEmpty() }?.joinToString("; "),
            absoluteKeywordLocation = output.schemaLocation?.takeIf { it.isNotBlank() },
        )
    }

    private fun metadata(output: OutputUnit, schema: Schema): ConfigValidationMetadata? {
        val schemaNode = output.schemaLocation
            ?.substringAfter('#', "")
            ?.let { fragment -> schema.getSchemaNode().at(fragment) }
            ?.takeUnless(JsonNode::isMissingNode)
            ?: return null

        return ConfigValidationMetadata(
            title = schemaNode["title"]?.asText(),
            keyword = output.evaluationPath?.keyword(),
            description = schemaNode["description"]?.asText(),
            deprecated = schemaNode["deprecated"]?.asBoolean(),
            deprecationMessage = schemaNode["deprecationMessage"]?.asText(),
        )
    }

    private fun String.keyword(): String? {
        return split('/')
            .asReversed()
            .firstOrNull { it.isNotEmpty() && it.toIntOrNull() == null }
            ?.decodePointerToken()
    }

    private fun String.decodePointerToken(): String = replace("~1", "/").replace("~0", "~")
    private fun outputPath(path: String?): String = when (path) {
        null, "", "/", "#" -> ""
        else -> path
    }

    private val ConfigSchemaOutputFormat.networkOutputFormat: OutputFormat<OutputUnit>
        get() = when (this) {
            ConfigSchemaOutputFormat.LIST -> OutputFormat.LIST
            ConfigSchemaOutputFormat.HIERARCHICAL -> OutputFormat.HIERARCHICAL
        }
}
