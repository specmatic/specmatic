package io.specmatic.core.config.v3.components.services

import com.fasterxml.jackson.annotation.JsonIgnore
import io.specmatic.core.config.HttpsConfiguration
import io.specmatic.core.ResiliencyTestSuite
import io.specmatic.core.SpecificationSourceEntry
import io.specmatic.core.config.nonNullElse
import io.specmatic.core.config.v3.Data
import io.specmatic.core.config.v3.RefOrValue
import io.specmatic.core.config.v3.ValidationContext
import io.specmatic.core.config.ConfigPathMapper
import io.specmatic.core.config.v3.mapValueOrReference
import io.specmatic.core.config.v3.mapValue
import io.specmatic.core.config.v3.RefOrValueResolver
import io.specmatic.core.config.v3.ServerOrigin
import io.specmatic.core.config.v3.SpecmaticConfigV3Resolver
import io.specmatic.core.config.v3.components.ExampleDirectories
import io.specmatic.core.config.v3.components.runOptions.IRunOptions
import io.specmatic.core.config.v3.components.runOptions.OpenApiTestConfig
import io.specmatic.core.config.v3.components.runOptions.TestRunOptions
import io.specmatic.core.config.v3.components.runOptions.ConfigWithCert
import io.specmatic.core.config.v3.components.runOptions.ConfigWithFixtures
import io.specmatic.core.CertRegistry
import io.specmatic.core.config.v3.components.settings.TestSettings
import io.specmatic.core.config.v3.components.sources.SourceV3
import io.specmatic.core.config.v3.determineSpecTypeFor
import io.specmatic.core.config.v3.resolveElseThrow
import io.specmatic.reporter.model.SpecType
import io.specmatic.core.config.validation.ConfigValidationOutput
import java.io.File

data class TestServiceConfig(val service: RefOrValue<CommonServiceConfig<TestRunOptions, TestSettings>>) {
    fun validate(context: ValidationContext): List<ConfigValidationOutput> {
        val serviceContext = context.child("service")
        val validateDefinition: (Definition, TestRunOptions?, ValidationContext, ValidationContext) -> List<ConfigValidationOutput> = {
            definition, runOptions, definitionContext, runOptionsContext ->
                definition.validate(runOptions ?: TestRunOptions(), definitionContext, runOptionsContext)
        }

        val validateRunOptions: (TestRunOptions, ValidationContext) -> List<ConfigValidationOutput> = {
            runOptions, runOptionsContext -> runOptions.validate(runOptionsContext)
        }

        return serviceContext.check(
            reference = service,
            resolve = { value, resolver -> value.resolveElseThrow<TestRunOptions, TestSettings>(resolver) },
            validate = { value, valueContext -> value.validate(valueContext, validateRunOptions, validateDefinition) },
        )
    }

    fun mapPaths(
        mapper: ConfigPathMapper,
        configDirectory: File,
        sourceReferences: Map<String, SourceV3>,
        resolver: RefOrValueResolver,
    ): TestServiceConfig = copy(
        service = service.mapValueOrReference(
            resolver = resolver,
            resolve = { ref, refResolver -> ref.resolveElseThrow<TestRunOptions, TestSettings>(refResolver) },
            transform = { mapService(configDirectory, mapper.child("service"), sourceReferences, it) },
            transformReference = { mapService(configDirectory, mapper.child("service"), sourceReferences, it, mapDefinitions = false) },
        )
    )

    @JsonIgnore
    fun getSpecDefinitionFor(specFile: File, resolver: RefOrValueResolver): SpecificationDefinition? {
        val serviceConfig = service.resolveElseThrow(resolver)
        return serviceConfig.definitions.map { it.definition }.firstNotNullOfOrNull { definition ->
            val source = definition.source.resolveElseThrow(resolver)
            definition.specs.firstOrNull { specDefinition -> specDefinition.matchesFile(source, specFile) }
        }
    }

    @JsonIgnore
    fun getSettings(mergeWith: TestSettings? = null, resolver: RefOrValueResolver): TestSettings? {
        val serviceConfig = service.resolveElseThrow(resolver)
        val testSettings = serviceConfig.settings?.resolveElseThrow(resolver)
        return testSettings.nonNullElse(mergeWith, TestSettings::merge)
    }

    @JsonIgnore
    fun getRunOptions(resolver: RefOrValueResolver, specType: SpecType): IRunOptions? {
        val serviceConfig = service.resolveElseThrow(resolver)
        val runOptions = serviceConfig.runOptions?.resolveElseThrow(resolver) ?: return null
        return runOptions.getRunOptionsFor(specType)
    }

    @JsonIgnore
    fun getOpenApiTestConfig(resolver: RefOrValueResolver): OpenApiTestConfig? {
        val runOptions = getRunOptions(resolver, SpecType.OPENAPI) ?: return null
        return runOptions as? OpenApiTestConfig
    }

    @JsonIgnore
    fun getSources(resolver: RefOrValueResolver): List<SourceV3> {
        val service = service.resolveElseThrow(resolver)
        return service.definitions.map { it.definition }.map { definition ->
            definition.source.resolveElseThrow(resolver)
        }
    }

    @JsonIgnore
    fun getSourcesContaining(specFile: File, resolver: RefOrValueResolver): SourceV3? {
        val service = service.resolveElseThrow(resolver)
        return service.definitions.map { it.definition }.firstNotNullOfOrNull { definition ->
            val source = definition.source.resolveElseThrow(resolver)
            val containsSpec = definition.specs.any { it.matchesFile(source, specFile) }
            source.takeIf { containsSpec }
        }
    }

    @JsonIgnore
    fun getSpecificationSources(resolver: RefOrValueResolver, testSettings: TestSettings?): Map<SourceV3, List<SpecificationSourceEntry>> {
        val service = service.resolveElseThrow(resolver)
        return service.definitions.map { it.definition }.flatMap { definition ->
            val examples = getExampleDirs(resolver)
            val resilientSuite = testSettings?.schemaResiliencyTests
            val source = definition.source.resolveElseThrow(resolver)
            definition.specs.map {
                it.toSpecificationSource(source, resilientSuite, examples) { specId, file ->
                    getServerOrigin(specId, file, resolver)
                }
            }.map { spec -> source to spec }
        }.groupBy(keySelector = { it.first }, valueTransform = { it.second })
    }

    @JsonIgnore
    fun getExampleDirs(specFile: File, resolver: RefOrValueResolver): List<String>? {
        val service = service.resolveElseThrow(resolver)
        val containsDefinition = service.definitions.map { it.definition }.any { definition ->
            val source = definition.source.resolveElseThrow(resolver)
            definition.specs.any { it.matchesFile(source, specFile) }
        }

        if (!containsDefinition) return null
        return service.data?.toExampleDirs(resolver)
    }

    @JsonIgnore
    fun getExampleDirs(resolver: RefOrValueResolver): List<String>? {
        val service = service.resolveElseThrow(resolver)
        return service.data?.toExampleDirs(resolver)
    }

    @JsonIgnore
    fun getDictionaryPath(resolver: RefOrValueResolver): String? {
        val service = service.resolveElseThrow(resolver)
        return service.data?.dictionary?.resolveElseThrow(resolver)?.path
    }

    @JsonIgnore
    fun getCerts(resolver: RefOrValueResolver): List<Pair<ServerOrigin, HttpsConfiguration>> {
        val serviceConfig = service.resolveElseThrow(resolver)
        return serviceConfig.definitions.map { it.definition }.flatMap { definition ->
            definition.specs.mapNotNull { specDefinition ->
                val specPath = specDefinition.getSpecificationPath().lowercase()
                val specType = if (specPath.endsWith(".wsdl")) SpecType.WSDL else SpecType.OPENAPI
                val runOptions = getRunOptions(resolver, specType) ?: return@mapNotNull null
                val runCert = (runOptions as? ConfigWithCert)?.cert?.resolveElseThrow(resolver) ?: return@mapNotNull null
                val specId = specDefinition.getSpecificationId()
                val baseUrl = runOptions.getServerOrigin(specId) ?: return@mapNotNull null
                Pair(baseUrl, runCert)
            }
        }
    }

    @JsonIgnore
    fun getFixturesCerts(
        resolver: RefOrValueResolver,
        specType: SpecType,
        configDirectory: File,
    ): CertRegistry {
        val runOptions = getRunOptions(resolver, specType) ?: return CertRegistry.empty()
        val fixtures = (runOptions as? ConfigWithFixtures)?.fixtures ?: return CertRegistry.empty()
        return fixtures.addCertsTo(CertRegistry.empty(), resolver, configDirectory)
    }

    fun copyResiliencyTestsConfig(resolver: RefOrValueResolver, resiliencyTestSuite: ResiliencyTestSuite): TestServiceConfig {
        val service = this.service.resolveElseThrow(resolver)
        val settings = service.settings?.resolveElseThrow(resolver) ?: TestSettings()
        val updatedSettings = settings.copy(schemaResiliencyTests = resiliencyTestSuite)
        return this.copy(service = RefOrValue.Value(service.copy(settings = RefOrValue.Value(updatedSettings))))
    }

    fun withTestMode(resolver: RefOrValueResolver, strictMode: Boolean?, lenientMode: Boolean?): TestServiceConfig {
        val service = this.service.resolveElseThrow(resolver)
        val settings = service.settings?.resolveElseThrow(resolver) ?: TestSettings()
        val updatedSettings = TestSettings(strictMode = strictMode, lenientMode = lenientMode).merge(settings)
        return this.copy(service = RefOrValue.Value(service.copy(settings = RefOrValue.Value(updatedSettings))))
    }

    fun withTestTimeout(resolver: RefOrValueResolver, timeout: Long): TestServiceConfig {
        val service = this.service.resolveElseThrow(resolver)
        val settings = service.settings?.resolveElseThrow(resolver) ?: TestSettings()
        val updatedSettings = TestSettings(timeoutInMilliseconds = timeout).merge(settings)
        return this.copy(service = RefOrValue.Value(service.copy(settings = RefOrValue.Value(updatedSettings))))
    }

    fun withBaseUrl(resolver: SpecmaticConfigV3Resolver, testBaseURL: String): TestServiceConfig {
        val service = this.service.resolveElseThrow(resolver)
        val runOpts = service.runOptions?.resolveElseThrow(resolver) ?: TestRunOptions()
        val openApiRunOpts = runOpts.openapi?.copy(baseUrl = testBaseURL) ?: OpenApiTestConfig(baseUrl = testBaseURL)
        val updatedRunOpts = runOpts.copy(openapi = openApiRunOpts)
        return copy(service = RefOrValue.Value(service.copy(runOptions = RefOrValue.Value(updatedRunOpts))))
    }

    fun withTestFilter(resolver: RefOrValueResolver, filter: String): TestServiceConfig {
        val service = this.service.resolveElseThrow(resolver)
        val runOpts = service.runOptions?.resolveElseThrow(resolver) ?: TestRunOptions()
        val openApiRunOpts = runOpts.openapi ?: OpenApiTestConfig()
        val updatedOpenApiRunOpts = openApiRunOpts.copy(filter = filter)
        val updatedRunOpts = runOpts.copy(openapi = updatedOpenApiRunOpts)
        return copy(service = RefOrValue.Value(service.copy(runOptions = RefOrValue.Value(updatedRunOpts))))
    }

    fun withMatchBranch(resolver: RefOrValueResolver, matchBranch: Boolean): TestServiceConfig {
        val service = this.service.resolveElseThrow(resolver)
        val updatedDefinition = service.definitions.map { wrappedDefinition ->
            val definition = wrappedDefinition.definition
            val source = definition.source.resolveElseThrow(resolver).withMatchBranch(matchBranch)
            wrappedDefinition.copy(definition = definition.copy(source = RefOrValue.Value(source)))
        }
        return this.copy(service = RefOrValue.Value(service.copy(definitions = updatedDefinition)))
    }

    fun withCanonicalizedDefinitionFilesystemSources(resolver: RefOrValueResolver, workingDirectory: File): TestServiceConfig {
        val updatedService = this.service
            .resolveElseThrow(resolver)
            .withCanonicalizedDefinitionFilesystemSources(resolver,workingDirectory)
        return this.copy(service = RefOrValue.Value(updatedService))
    }

    fun withExamples(resolver: SpecmaticConfigV3Resolver, exampleDirectories: List<String>): TestServiceConfig {
        val service = this.service.resolveElseThrow(resolver)
        val existingData = service.data ?: Data()
        val existingExamples = existingData.examples?.resolveElseThrow(resolver).orEmpty()
        val updatedExamples = existingExamples.plus(RefOrValue.Value(ExampleDirectories(directories = exampleDirectories)))
        return this.copy(
            service = RefOrValue.Value(
                value = service.copy(data = existingData.copy(examples = RefOrValue.Value(updatedExamples)))
            )
        )
    }

    @JsonIgnore
    private fun getServerOrigin(specId: String?, specFile: File, resolver: RefOrValueResolver): ServerOrigin? {
        val specTypesToCheck = determineSpecTypeFor(specFile)
        return specTypesToCheck.firstNotNullOfOrNull {
            val runOptions = getRunOptions(resolver, it) ?: return@firstNotNullOfOrNull null
            runOptions.getServerOrigin(specId)
        }
    }

    private fun mapService(
        configDirectory: File,
        mapper: ConfigPathMapper,
        sourceReferences: Map<String, SourceV3>,
        service: CommonServiceConfig<TestRunOptions, TestSettings>,
        mapDefinitions: Boolean = true,
    ): CommonServiceConfig<TestRunOptions, TestSettings> {
        return service.copy(
            data = service.data?.mapPaths(mapper.child("data"), configDirectory),
            settings = service.settings?.mapValue { it.mapPaths(mapper.child("settings"), configDirectory) },
            runOptions = service.runOptions?.mapValue { it.mapPaths(mapper.child("runOptions"), configDirectory) },
            definitions = if (mapDefinitions) {
                service.definitions.mapIndexed { index, definition ->
                    definition.mapPaths(
                        configDirectory = configDirectory,
                        sourceReferences = sourceReferences,
                        mapper = mapper.child("definitions").child(index),
                    )
                }
            } else {
                service.definitions
            },
        )
    }
}
