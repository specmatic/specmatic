package io.specmatic.core.config.v3.components.runOptions

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import io.specmatic.core.config.SpecmaticSpecConfig
import io.specmatic.core.config.v3.ApplicableProtocolConfig
import io.specmatic.core.config.v3.FixturesConfig
import io.specmatic.core.config.v3.ValueWithContext
import io.specmatic.core.config.v3.ServerOrigin
import io.specmatic.core.config.v3.ValidationContext
import io.specmatic.core.config.v3.resolveElseThrow
import io.specmatic.core.config.HttpsConfiguration
import io.specmatic.core.config.ConfigPathMapper
import io.specmatic.core.config.v3.components.services.SpecificationDefinition
import java.io.File
import io.specmatic.reporter.model.SpecType
import io.specmatic.core.config.validation.ConfigValidationOutput

interface IRunOptions {
    val specs: List<IRunOptionSpecification>?
    val config: Map<String, Any>

    fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): IRunOptions

    fun validateForSpecFile(specFile: File, definition: SpecificationDefinition, validationContext: ValidationContext): List<ConfigValidationOutput> = emptyList()

    @JsonIgnore
    fun getServerOrigin(specId: String? = null): ServerOrigin?

    @JsonIgnore
    fun getMatchingSpecification(id: String): IRunOptionSpecification? {
        return specs?.firstOrNull { it.getId() == id }
    }

    @JsonIgnore
    fun getMatchingSpecificationWithIndex(id: String): IndexedValue<IRunOptionSpecification>? {
        return specs?.withIndex()?.firstOrNull { it.value.getId() == id }
    }

    fun toSpecmaticSpecConfig(specId: String?): SpecmaticSpecConfig {
        val matching = if (specId != null) getMatchingSpecification(specId) else null
        return SpecmaticSpecConfig(getServerOrigin(specId)?.baseUrl, matching, config)
    }
}

fun IRunOptions.validateProtocolConfigForSpecFile(
    specFile: File,
    runOptionType: RunOptionType,
    definition: SpecificationDefinition,
    validationContext: ValidationContext,
): List<ConfigValidationOutput> {
    val specificationId = definition.getSpecificationId()
    val matchingOverride = specificationId?.let(::getMatchingSpecificationWithIndex)
    val runOptions = ValueWithContext(value = this, context = validationContext)
    val specOverrideConfig = matchingOverride?.let { (index, specification) ->
        ApplicableProtocolConfig.Override(
            runOptions = runOptions,
            runOptionType = runOptionType,
            specOverride = ValueWithContext(
                value = specification,
                context = validationContext.child("specs").child(index),
            ),
        )
    }

    return validationContext.validateProtocolConfig(
        specFile = specFile,
        definition = definition,
        configuration = specOverrideConfig ?: ApplicableProtocolConfig.Global(
            runOptions = runOptions,
            runOptionType = runOptionType,
        ),
    )
}

data class RunOptions(
    val openapi: OpenApiRunOptions? = null,
    val wsdl: WsdlRunOptions? = null,
    val asyncapi: AsyncApiRunOptions? = null,
    val graphqlsdl: GraphQLSdlRunOptions? = null,
    val protobuf: ProtobufRunOptions? = null,
    val arazzo: ArazzoRunOptions? = null,
) {
    fun validate(context: ValidationContext): List<ConfigValidationOutput> {
        return listOfNotNull(
            openapi?.validate(context.child("openapi")),
            wsdl?.validate(context.child("wsdl")),
            asyncapi?.validate(context.child("asyncapi")),
            graphqlsdl?.validate(context.child("graphqlsdl")),
            protobuf?.validate(context.child("protobuf")),
        ).flatten()
    }

    fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): RunOptions = copy(
        wsdl = wsdl?.mapPaths(mapper.child("wsdl"), configDirectory),
        openapi = openapi?.mapPaths(mapper.child("openapi"), configDirectory),
        asyncapi = asyncapi?.mapPaths(mapper.child("asyncapi"), configDirectory),
        protobuf = protobuf?.mapPaths(mapper.child("protobuf"), configDirectory),
        graphqlsdl = graphqlsdl?.mapPaths(mapper.child("graphqlsdl"), configDirectory),
        arazzo = arazzo?.mapPaths(mapper.child("arazzo"), configDirectory),
    )
}

data class TestRunOptions(
    val openapi: OpenApiTestConfig? = null,
    val wsdl: WsdlTestConfig? = null,
    val asyncapi: AsyncApiTestConfig? = null,
    val graphqlsdl: GraphQLSdlTestConfig? = null,
    val protobuf: ProtobufTestConfig? = null,
    val arazzo: ArazzoTestConfig? = null,
) {
    fun validate(context: ValidationContext): List<ConfigValidationOutput> {
        return listOfNotNull(
            openapi?.validate(context.child("openapi")),
            wsdl?.validate(context.child("wsdl")),
            asyncapi?.validate(context.child("asyncapi")),
            graphqlsdl?.validate(context.child("graphqlsdl")),
            protobuf?.validate(context.child("protobuf")),
        ).flatten()
    }

    fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): TestRunOptions = copy(
        wsdl = wsdl?.mapPaths(mapper.child("wsdl"), configDirectory),
        openapi = openapi?.mapPaths(mapper.child("openapi"), configDirectory),
        asyncapi = asyncapi?.mapPaths(mapper.child("asyncapi"), configDirectory),
        protobuf = protobuf?.mapPaths(mapper.child("protobuf"), configDirectory),
        graphqlsdl = graphqlsdl?.mapPaths(mapper.child("graphqlsdl"), configDirectory),
        arazzo = arazzo?.mapPaths(mapper.child("arazzo"), configDirectory),
    )

    @JsonIgnore
    fun hasSpecOverride(specId: String): Boolean {
        return collectOverriddenSpecIds().contains(specId)
    }

    @JsonIgnore
    fun dropNoOpSpecificationOverrides(): TestRunOptions {
        return copy(
            wsdl = wsdl?.copy(specs = wsdl.specs.filterOverrides()),
            openapi = openapi?.copy(specs = openapi.specs.filterOverrides()),
            protobuf = protobuf?.copy(specs = protobuf.specs.filterOverrides()),
            asyncapi = asyncapi?.copy(specs = asyncapi.specs.filterOverrides()),
            graphqlsdl = graphqlsdl?.copy(specs = graphqlsdl.specs.filterOverrides()),
            arazzo = arazzo?.copy(specs = arazzo.specs.filterOverrides()),
        )
    }

    @JsonIgnore
    private fun collectOverriddenSpecIds(): Set<String> {
        return buildSet {
            addAll(wsdl?.specs.collectSpecIds())
            addAll(openapi?.specs.collectSpecIds())
            addAll(asyncapi?.specs.collectSpecIds())
            addAll(protobuf?.specs.collectSpecIds())
            addAll(graphqlsdl?.specs.collectSpecIds())
            addAll(arazzo?.specs.collectSpecIds())
        }
    }

    @JsonIgnore
    fun getRunOptionsFor(specType: SpecType): IRunOptions? {
        return when(specType) {
            SpecType.WSDL -> wsdl
            SpecType.OPENAPI -> openapi
            SpecType.ASYNCAPI -> asyncapi
            SpecType.PROTOBUF -> protobuf
            SpecType.GRAPHQL -> graphqlsdl
            SpecType.ARAZZO -> arazzo
        }
    }

    @JsonIgnore
    fun getRunOptionsForOrDefault(specType: SpecType): IRunOptions {
        return getRunOptionsFor(specType) ?: when (specType) {
            SpecType.OPENAPI -> OpenApiTestConfig()
            SpecType.WSDL -> WsdlTestConfig()
            SpecType.ASYNCAPI -> AsyncApiTestConfig()
            SpecType.GRAPHQL -> GraphQLSdlTestConfig()
            SpecType.PROTOBUF -> ProtobufTestConfig()
            SpecType.ARAZZO -> ArazzoTestConfig()
        }
    }
}

data class MockRunOptions(
    val openapi: OpenApiMockConfig? = null,
    val wsdl: WsdlMockConfig? = null,
    val asyncapi: AsyncApiMockConfig? = null,
    val graphqlsdl: GraphQLSdlMockConfig? = null,
    val protobuf: ProtobufMockConfig? = null,
    val arazzo: ArazzoMockConfig? = null,
) {
    fun validate(context: ValidationContext): List<ConfigValidationOutput> {
        return listOfNotNull(
            openapi?.validate(context.child("openapi")),
            wsdl?.validate(context.child("wsdl")),
            asyncapi?.validate(context.child("asyncapi")),
            graphqlsdl?.validate(context.child("graphqlsdl")),
            protobuf?.validate(context.child("protobuf")),
        ).flatten()
    }

    fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): MockRunOptions = copy(
        wsdl = wsdl?.mapPaths(mapper.child("wsdl"), configDirectory),
        openapi = openapi?.mapPaths(mapper.child("openapi"), configDirectory),
        protobuf = protobuf?.mapPaths(mapper.child("protobuf"), configDirectory),
        asyncapi = asyncapi?.mapPaths(mapper.child("asyncapi"), configDirectory),
        graphqlsdl = graphqlsdl?.mapPaths(mapper.child("graphqlsdl"), configDirectory),
        arazzo = arazzo?.mapPaths(mapper.child("arazzo"), configDirectory),
    )

    @JsonIgnore
    fun hasSpecOverride(specId: String): Boolean {
        return collectOverriddenSpecIds().contains(specId)
    }

    @JsonIgnore
    fun dropNoOpSpecificationOverrides(): MockRunOptions {
        return copy(
            wsdl = wsdl?.copy(specs = wsdl.specs.filterOverrides()),
            openapi = openapi?.copy(specs = openapi.specs.filterOverrides()),
            protobuf = protobuf?.copy(specs = protobuf.specs.filterOverrides()),
            asyncapi = asyncapi?.copy(specs = asyncapi.specs.filterOverrides()),
            graphqlsdl = graphqlsdl?.copy(specs = graphqlsdl.specs.filterOverrides()),
            arazzo = arazzo?.copy(specs = arazzo.specs.filterOverrides()),
        )
    }

    @JsonIgnore
    private fun collectOverriddenSpecIds(): Set<String> {
        return buildSet {
            addAll(wsdl?.specs.collectSpecIds())
            addAll(openapi?.specs.collectSpecIds())
            addAll(asyncapi?.specs.collectSpecIds())
            addAll(protobuf?.specs.collectSpecIds())
            addAll(graphqlsdl?.specs.collectSpecIds())
            addAll(arazzo?.specs.collectSpecIds())
        }
    }

    @JsonIgnore
    fun getRunOptionsFor(specType: SpecType): IRunOptions? {
        return when(specType) {
            SpecType.WSDL -> wsdl
            SpecType.OPENAPI -> openapi
            SpecType.ASYNCAPI -> asyncapi
            SpecType.PROTOBUF -> protobuf
            SpecType.GRAPHQL -> graphqlsdl
            SpecType.ARAZZO -> arazzo
        }
    }

    @JsonIgnore
    fun getRunOptionsForOrDefault(specType: SpecType): IRunOptions {
        return getRunOptionsFor(specType) ?: when (specType) {
            SpecType.OPENAPI -> OpenApiMockConfig()
            SpecType.WSDL -> WsdlMockConfig()
            SpecType.ASYNCAPI -> AsyncApiMockConfig()
            SpecType.GRAPHQL -> GraphQLSdlMockConfig()
            SpecType.PROTOBUF -> ProtobufMockConfig()
            SpecType.ARAZZO -> ArazzoMockConfig()
        }
    }
}

data class ContextDependentRunOptions(@get:JsonAnyGetter val rawValue: Map<String, Any?>) {
    companion object {
        @JvmStatic
        @JsonCreator
        fun create(@JsonAnySetter raw: Map<String, Any?>): ContextDependentRunOptions = ContextDependentRunOptions(raw)
    }
}

private fun <T : IRunOptionSpecification> List<T>?.filterOverrides(): List<T>? {
    return this?.filterNot(IRunOptionSpecification::isNoOpOverride)?.takeUnless { it.isEmpty() }
}

private fun <T : IRunOptionSpecification> List<T>?.collectSpecIds(): Set<String> {
    return this.orEmpty().mapNotNull(IRunOptionSpecification::getId).toSet()
}

private fun IRunOptions.validate(context: ValidationContext): List<ConfigValidationOutput> {
    val certErrors = if (this is ConfigWithCert) {
        this.cert?.let { certOrReference ->
            context.child("cert").check(
                reference = certOrReference,
                resolve = { value, resolver -> value.resolveElseThrow<HttpsConfiguration>(resolver) },
            )
        }.orEmpty()
    } else {
        emptyList()
    }

    val fixturesErrors = if (this is ConfigWithFixtures) {
        this.fixtures?.validate(context.child("fixtures")).orEmpty()
    } else {
        emptyList()
    }

    return certErrors + fixturesErrors
}
