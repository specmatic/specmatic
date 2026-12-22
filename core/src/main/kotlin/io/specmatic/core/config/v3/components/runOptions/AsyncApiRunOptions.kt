package io.specmatic.core.config.v3.components.runOptions

import com.fasterxml.jackson.annotation.*
import io.specmatic.core.config.ConfigPathMapper
import io.specmatic.core.config.v3.FixturesConfig
import io.specmatic.core.config.v3.ServerOrigin
import io.specmatic.core.config.v3.ValidationContext
import io.specmatic.core.config.v3.components.services.SpecificationDefinition
import io.specmatic.core.config.v3.spi.ProtocolConfig
import io.specmatic.core.config.v3.spi.ProtocolConfigServerExtractor
import io.specmatic.core.config.validation.ConfigValidationOutput
import java.io.File

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type", visible = true)
@JsonSubTypes(JsonSubTypes.Type(AsyncApiTestConfig::class, name = "test"), JsonSubTypes.Type(AsyncApiMockConfig::class, name = "mock"))
sealed interface AsyncApiRunOptions : IRunOptions {
    val type: RunOptionType?
    override fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): AsyncApiRunOptions

    @JsonIgnore
    override fun getServerOrigin(specId: String?): ServerOrigin? {
        val specOverride = specId?.let(::getMatchingSpecification)
        val runOptionsType = type ?: when (this) {
            is AsyncApiTestConfig -> RunOptionType.TEST
            is AsyncApiMockConfig -> RunOptionType.MOCK
        }

        return ProtocolConfigServerExtractor.extractNetworkOrigin(
            configuration = when (specOverride) {
                null -> ProtocolConfig.Global(runOptions = this, runOptionType = runOptionsType)
                else -> ProtocolConfig.Override(
                    runOptions = this,
                    spec = specOverride,
                    runOptionType = runOptionsType,
                )
            }
        )
    }
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
data class AsyncApiTestConfig(
    override val type: RunOptionType? = null,
    override val fixtures: FixturesConfig? = null,
    override val specs: List<RunOptionsSpecifications>? = null,
    @JsonIgnore private val _config: MutableMap<String, Any> = linkedMapOf()
) : AsyncApiRunOptions, ConfigWithFixtures {
    fun withConfig(newConfig: Map<String, Any>): AsyncApiTestConfig = copy(_config = LinkedHashMap(newConfig))

    override fun validateForSpecFile(specFile: File, definition: SpecificationDefinition, validationContext: ValidationContext): List<ConfigValidationOutput> {
        return validateProtocolConfigForSpecFile(
            specFile = specFile,
            definition = definition,
            runOptionType = type ?: RunOptionType.TEST,
            validationContext = validationContext.child("asyncapi"),
        )
    }

    override fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): AsyncApiTestConfig = copy(
        fixtures = fixtures?.mapPaths(mapper.child("fixtures"), configDirectory),
        specs = specs?.mapIndexed { index, spec ->
            spec.mapPaths(mapper.child("specs").child(index), configDirectory)
        }
    )

    init {
        require(type == null || type == RunOptionType.TEST) {
            "Invalid type '$type' for AsyncApiTestConfig, expected '${RunOptionType.TEST.value}'"
        }
    }

    @get:JsonAnyGetter
    override val config: Map<String, Any> get() = _config.toMap()

    @JsonAnySetter
    fun put(key: String, value: Any) {
        _config[key] = value
    }
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
data class AsyncApiMockConfig(
    override val type: RunOptionType? = null,
    override val fixtures: FixturesConfig? = null,
    override val specs: List<RunOptionsSpecifications>? = null,
    @JsonIgnore private val _config: MutableMap<String, Any> = linkedMapOf()
) : AsyncApiRunOptions, ConfigWithFixtures {
    fun withConfig(newConfig: Map<String, Any>): AsyncApiMockConfig = copy(_config = LinkedHashMap(newConfig))

    override fun validateForSpecFile(specFile: File, definition: SpecificationDefinition, validationContext: ValidationContext): List<ConfigValidationOutput> {
        return validateProtocolConfigForSpecFile(
            specFile = specFile,
            definition = definition,
            runOptionType = type ?: RunOptionType.MOCK,
            validationContext = validationContext.child("asyncapi"),
        )
    }

    override fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): AsyncApiMockConfig = copy(
        fixtures = fixtures?.mapPaths(mapper.child("fixtures"), configDirectory),
        specs = specs?.mapIndexed { index, spec ->
            spec.mapPaths(mapper.child("specs").child(index), configDirectory)
        }
    )

    init {
        require(type == null || type == RunOptionType.MOCK) {
            "Invalid type '$type' for AsyncApiMockConfig, expected '${RunOptionType.MOCK.value}'"
        }
    }

    @get:JsonAnyGetter
    override val config: Map<String, Any> get() = _config.toMap()

    @JsonAnySetter
    fun put(key: String, value: Any) {
        _config[key] = value
    }
}
