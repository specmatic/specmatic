package io.specmatic.core.config.v3.components.runOptions

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import io.specmatic.core.WorkflowConfiguration
import io.specmatic.core.config.HttpsConfiguration
import io.specmatic.core.config.v3.FixturesConfig
import io.specmatic.core.config.v3.RefOrValue
import io.specmatic.core.config.v3.ServerOrigin
import io.specmatic.core.config.v3.ValidationContext
import io.specmatic.core.config.v3.mapValue
import io.specmatic.core.config.ConfigPathMapper
import io.specmatic.core.config.v3.components.services.SpecificationDefinition
import io.specmatic.core.config.validation.ConfigValidationOutput
import java.io.File

interface ConfigWithCert { val cert: RefOrValue<HttpsConfiguration>? }
interface ConfigWithFixtures { val fixtures: FixturesConfig? }

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type", visible = true)
@JsonSubTypes(JsonSubTypes.Type(OpenApiTestConfig::class, name = "test"), JsonSubTypes.Type(OpenApiMockConfig::class, name = "mock"), JsonSubTypes.Type(OpenApiMockConfig::class, name = "stateful-mock"))
sealed interface OpenApiRunOptions : IRunOptions {
    val type: RunOptionType?
    override fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): OpenApiRunOptions

    @JsonIgnore
    override fun getServerOrigin(specId: String?): ServerOrigin? {
        val defaultHost = if (this is OpenApiTestConfig) "localhost" else "0.0.0.0"
        val specOverride = specId?.let(::getMatchingSpecification) as? OpenApiRunOptionsSpecifications
        return specOverride?.getServerOrigin(defaultHost) ?: when (this) {
            is OpenApiTestConfig -> getServerOrigin()
            is OpenApiMockConfig -> getServerOrigin()
        }
    }
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
data class OpenApiTestConfig(
    override val type: RunOptionType? = null,
    val baseUrl: String? = null,
    val host: String? = null,
    val port: Int? = null,
    val filter: String? = null,
    val workflow: WorkflowConfiguration? = null,
    val swaggerUiBaseUrl: String? = null,
    val swaggerUrl: String? = null,
    val actuatorUrl: String? = null,
    override val cert: RefOrValue<HttpsConfiguration>? = null,
    override val fixtures: FixturesConfig? = null,
    override val specs: List<OpenApiRunOptionsSpecifications>? = null
) : OpenApiRunOptions, ConfigWithCert, ConfigWithFixtures {
    override val config: Map<String, Any> = emptyMap()

    override fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): OpenApiTestConfig = copy(
        cert = cert?.mapValue { it.mapPaths(mapper.child("cert"), configDirectory) },
        fixtures = fixtures?.mapPaths(mapper.child("fixtures"), configDirectory),
        specs = specs?.mapIndexed { index, spec ->
            spec.mapPaths(mapper = mapper.child("specs").child(index), baseDirectory = configDirectory)
        }
    )

    @JsonIgnore
    fun getServerOrigin(): ServerOrigin? {
        if (baseUrl != null) return ServerOrigin.from(baseUrl)
        if (port == null) return null
        return ServerOrigin.from("http", host ?: "localhost", port)
    }

    init {
        require(type == null || type == RunOptionType.TEST) {
            "Invalid type '$type' for OpenApiTestConfig, expected '${RunOptionType.TEST.value}'"
        }
    }
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
data class OpenApiMockConfig(
    override val type: RunOptionType? = null,
    val baseUrl: String? = null,
    val host: String? = null,
    val port: Int? = null,
    val filter: String? = null,
    val logMode: String? = null,
    val logsDirPath: String? = null,
    override val cert: RefOrValue<HttpsConfiguration>? = null,
    override val fixtures: FixturesConfig? = null,
    override val specs: List<OpenApiRunOptionsSpecifications>? = null
) : OpenApiRunOptions, ConfigWithCert, ConfigWithFixtures {
    override val config: Map<String, Any> = emptyMap()

    override fun validateForSpecFile(specFile: File, definition: SpecificationDefinition, validationContext: ValidationContext): List<ConfigValidationOutput> {
        return validateProtocolConfigForSpecFile(
            specFile = specFile,
            definition = definition,
            runOptionType = type ?: RunOptionType.MOCK,
            validationContext = validationContext.child("openapi"),
        )
    }

    override fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): OpenApiMockConfig = copy(
        cert = cert?.mapValue { it.mapPaths(mapper.child("cert"), configDirectory) },
        fixtures = fixtures?.mapPaths(mapper.child("fixtures"), configDirectory),
        logsDirPath = logsDirPath?.let { mapper.child("logsDirPath").map(it, configDirectory) },
        specs = specs?.mapIndexed { index, spec ->
            spec.mapPaths(mapper = mapper.child("specs").child(index), baseDirectory = configDirectory)
        }
    )

    @JsonIgnore
    fun getServerOrigin(): ServerOrigin? {
        if (baseUrl != null) return ServerOrigin.from(baseUrl)
        if (port == null) return null
        val scheme = if (cert == null) "http" else "https"
        return ServerOrigin.from(scheme, host ?: "0.0.0.0", port)
    }

    init {
        require(type == null || type in setOf(RunOptionType.MOCK, RunOptionType.STATEFUL_MOCK)) {
            "Invalid type '$type' for OpenApiMockConfig, expected '${RunOptionType.MOCK.value}' or '${RunOptionType.STATEFUL_MOCK}'"
        }
    }
}
