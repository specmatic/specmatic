package io.specmatic.core.config.v3.components.runOptions

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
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
@JsonSubTypes(JsonSubTypes.Type(GraphQLSdlTestConfig::class, name = "test"), JsonSubTypes.Type(GraphQLSdlMockConfig::class, name = "mock"))
sealed interface GraphQLSdlRunOptions : IRunOptions {
    val type: RunOptionType?
    override fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): GraphQLSdlRunOptions

    @JsonIgnore
    override fun getServerOrigin(specId: String?): ServerOrigin? {
        val specOverride = specId?.let(::getMatchingSpecification)
        val runOptionsType = type ?: when (this) {
            is GraphQLSdlTestConfig -> RunOptionType.TEST
            is GraphQLSdlMockConfig -> RunOptionType.MOCK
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
data class GraphQLSdlTestConfig(
    override val type: RunOptionType? = null,
    override val fixtures: FixturesConfig? = null,
    override val specs: List<RunOptionsSpecifications>? = null,
    @JsonIgnore private val _config: MutableMap<String, Any> = linkedMapOf()
) : GraphQLSdlRunOptions, ConfigWithFixtures {
    override fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): GraphQLSdlTestConfig = copy(
        fixtures = fixtures?.mapPaths(mapper.child("fixtures"), configDirectory),
        specs = specs?.mapIndexed { index, spec ->
            spec.mapPaths(mapper.child("specs").child(index), configDirectory)
        }
    )

    init {
        require(type == null || type == RunOptionType.TEST) {
            "Invalid type '$type' for GraphQLSdlTestConfig, expected '${RunOptionType.TEST.value}'"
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
data class GraphQLSdlMockConfig(
    override val type: RunOptionType? = null,
    override val fixtures: FixturesConfig? = null,
    override val specs: List<RunOptionsSpecifications>? = null,
    @JsonIgnore private val _config: MutableMap<String, Any> = linkedMapOf()
) : GraphQLSdlRunOptions, ConfigWithFixtures {
    override fun validateForSpecFile(specFile: File, definition: SpecificationDefinition, validationContext: ValidationContext): List<ConfigValidationOutput> {
        return validateProtocolConfigForSpecFile(
            specFile = specFile,
            definition = definition,
            runOptionType = type ?: RunOptionType.MOCK,
            validationContext = validationContext.child("graphqlsdl"),
        )
    }

    override fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): GraphQLSdlMockConfig = copy(
        fixtures = fixtures?.mapPaths(mapper.child("fixtures"), configDirectory),
        specs = specs?.mapIndexed { index, spec ->
            spec.mapPaths(mapper.child("specs").child(index), configDirectory)
        }
    )

    init {
        require(type == null || type == RunOptionType.MOCK) {
            "Invalid type '$type' for GraphQLSdlMockConfig, expected '${RunOptionType.MOCK.value}'"
        }
    }

    @get:JsonAnyGetter
    override val config: Map<String, Any> get() = _config.toMap()

    @JsonAnySetter
    fun put(key: String, value: Any) {
        _config[key] = value
    }
}
