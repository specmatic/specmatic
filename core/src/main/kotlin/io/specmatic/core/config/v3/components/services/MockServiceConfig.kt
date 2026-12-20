package io.specmatic.core.config.v3.components.services

import com.fasterxml.jackson.annotation.JsonIgnore
import io.specmatic.core.SpecificationSourceEntry
import io.specmatic.core.config.HttpsConfiguration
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
import io.specmatic.core.CertRegistry
import io.specmatic.core.config.v3.components.runOptions.ConfigWithCert
import io.specmatic.core.config.v3.components.runOptions.ConfigWithFixtures
import io.specmatic.core.config.v3.components.runOptions.IRunOptions
import io.specmatic.core.config.v3.components.runOptions.MockRunOptions
import io.specmatic.core.config.v3.components.runOptions.OpenApiMockConfig
import io.specmatic.core.config.v3.components.settings.MockSettings
import io.specmatic.core.config.v3.components.sources.SourceV3
import io.specmatic.core.config.v3.determineSpecTypeFor
import io.specmatic.core.config.v3.resolveElseThrow
import io.specmatic.core.utilities.FileAssociation
import io.specmatic.reporter.model.SpecType
import io.specmatic.core.config.validation.ConfigValidationOutput
import java.io.File
import kotlin.collections.orEmpty
import kotlin.collections.plus

data class MockServiceConfig(val services: List<Value>, val data: Data? = null, val settings: RefOrValue<MockSettings>? = null) {
    fun validate(context: ValidationContext): List<ConfigValidationOutput> {
        val serviceOutput = services.flatMapIndexed { index, entry ->
            val serviceContext = context.child("services").child(index).child("service")
            val validateDefinition: (Definition, MockRunOptions?, ValidationContext, ValidationContext) -> List<ConfigValidationOutput> = {
                definition, runOptions, definitionContext, runOptionsContext ->
                    definition.validate(runOptions ?: MockRunOptions(), definitionContext, runOptionsContext)
            }

            val validateRunOptions: (MockRunOptions, ValidationContext) -> List<ConfigValidationOutput> = {
                runOptions, runOptionsContext -> runOptions.validate(runOptionsContext)
            }

            serviceContext.check(
                reference = entry.service,
                resolve = { value, resolver -> value.resolveElseThrow<MockRunOptions, MockSettings>(resolver) },
                validate = { value, valueContext -> value.validate(valueContext, validateRunOptions, validateDefinition) },
            )
        }

        val settingsOutput = settings?.let { reference ->
            context.child("settings").check(
                reference = reference,
                resolve = { value, resolver -> value.resolveElseThrow<MockSettings>(resolver) },
            )
        }.orEmpty()

        return serviceOutput + settingsOutput + data?.validate(context.child("data")).orEmpty()
    }

    data class Value(val service: RefOrValue<CommonServiceConfig<MockRunOptions, MockSettings>>)

    fun mapPaths(
        mapper: ConfigPathMapper,
        configDirectory: File,
        sourceReferences: Map<String, SourceV3>,
        resolver: RefOrValueResolver,
    ): MockServiceConfig = copy(
        data = data?.mapPaths(mapper.child("data"), configDirectory),
        services = services.mapIndexed { index, value ->
            mapService(index, value, configDirectory, mapper, resolver, sourceReferences)
        },
    )

    @JsonIgnore
    fun getSpecification(specId: String, resolver: RefOrValueResolver): File? {
        return services.firstNotNullOfOrNull { service ->
            val serviceConfig = service.service.resolveElseThrow(resolver)
            serviceConfig.definitions.firstNotNullOfOrNull { entry ->
                val definition = entry.definition
                definition.specs
                    .firstOrNull { it.getSpecificationId() == specId }
                    ?.toFile(definition.source.resolveElseThrow(resolver))
            }
        }
    }

    @JsonIgnore
    fun getService(specFile: File, resolver: RefOrValueResolver): CommonServiceConfig<MockRunOptions, MockSettings>? {
        return this.services.firstOrNull { service ->
            val serviceConfig = service.service.resolveElseThrow(resolver)
            serviceConfig.definitions.map { it.definition }.any { definition ->
                val source = definition.source.resolveElseThrow(resolver)
                definition.specs.any { specDefinition -> specDefinition.matchesFile(source, specFile) }
            }
        }?.service?.resolveElseThrow(resolver)
    }

    @JsonIgnore
    fun getSpecDefinitionFor(specFile: File, service: CommonServiceConfig<MockRunOptions, MockSettings>, resolver: RefOrValueResolver): SpecificationDefinition? {
        return service.definitions.map { it.definition }.firstNotNullOfOrNull { definition ->
            val source = definition.source.resolveElseThrow(resolver)
            definition.specs.firstOrNull { specDefinition -> specDefinition.matchesFile(source, specFile) }
        }
    }

    @JsonIgnore
    fun getSettings(service: CommonServiceConfig<MockRunOptions, MockSettings>, mergeWith: MockSettings? = null, resolver: RefOrValueResolver): MockSettings? {
        val mockSettings = settings?.resolveElseThrow(resolver)
        val mergedMockSettings = mockSettings.nonNullElse(mergeWith, MockSettings::merge)
        val serviceMockSettings = service.settings?.resolveElseThrow(resolver)
        return serviceMockSettings.nonNullElse(mergedMockSettings, MockSettings::merge)
    }

    @JsonIgnore
    fun getRunOptions(service: CommonServiceConfig<MockRunOptions, MockSettings>, resolver: RefOrValueResolver, specType: SpecType): IRunOptions? {
        val runOptions = service.runOptions?.resolveElseThrow(resolver)
        return runOptions?.getRunOptionsFor(specType)
    }

    @JsonIgnore
    fun getSources(resolver: RefOrValueResolver): List<SourceV3> {
        return services.map { it.service }.flatMap { serviceRef ->
            val service = serviceRef.resolveElseThrow(resolver)
            service.definitions.map { defRef ->
                val definition = defRef.definition
                definition.source.resolveElseThrow(resolver)
            }
        }
    }

    @JsonIgnore
    fun getSpecificationSources(resolver: RefOrValueResolver): Map<SourceV3, List<SpecificationSourceEntry>> {
        val dependencyExamples = data?.toExampleDirs(resolver)
        return services.map { it.service }.flatMap { serviceRef ->
            val service = serviceRef.resolveElseThrow(resolver)
            service.definitions.flatMap { defRef ->
                val definition = defRef.definition
                val source = definition.source.resolveElseThrow(resolver)
                val serviceExamples = service.data?.toExampleDirs(resolver)
                val examples = mergeExamples(dependencyExamples, serviceExamples)
                definition.specs.map {
                    it.toSpecificationSource(source, null, examples) { specId, file ->
                        getServerOrigin(specId, file, service, resolver)
                    }
                }.map { spec -> source to spec }
            }
        }.groupBy(keySelector = { it.first }, valueTransform = { it.second })
    }

    @JsonIgnore
    fun getExampleDirs(specFile: File, resolver: RefOrValueResolver): List<String> {
        val service = getService(specFile, resolver) ?: return emptyList()
        val dependencyExamples = data?.toExampleDirs(resolver)
        val serviceExamples = service.data?.toExampleDirs(resolver)
        return mergeExamples(dependencyExamples, serviceExamples).orEmpty()
    }

    @JsonIgnore
    fun getAllSpecifications(resolver: RefOrValueResolver): List<String> {
        return services.map { it.service }.flatMap { serviceRef ->
            val service = serviceRef.resolveElseThrow(resolver)
            service.definitions.flatMap { defRef ->
                val definition = defRef.definition
                definition.specs.map { it.getSpecificationPath() }
            }
        }
    }

    private fun mergeExamples(fromDeps: List<String>?, fromService: List<String>?): List<String>? {
        if (fromDeps == null && fromService == null) return null
        return fromService.orEmpty().plus(fromDeps.orEmpty())
    }

    @JsonIgnore
    private fun getServerOrigin(specId: String?, specFile: File, service: CommonServiceConfig<MockRunOptions, MockSettings>, resolver: RefOrValueResolver): ServerOrigin? {
        val specTypesToCheck = determineSpecTypeFor(specFile)
        return specTypesToCheck.firstNotNullOfOrNull {
            val runOptions = getRunOptions(service, resolver, it) ?: return@firstNotNullOfOrNull null
            runOptions.getServerOrigin(specId)
        }
    }

    @JsonIgnore
    fun getSourcesContaining(specFile: File, resolver: SpecmaticConfigV3Resolver): SourceV3? {
        return services.map { it.service }.firstNotNullOfOrNull { serviceRef ->
            val service = serviceRef.resolveElseThrow(resolver)
            service.definitions.map { it.definition }.firstNotNullOfOrNull { definition ->
                val source = definition.source.resolveElseThrow(resolver)
                val containsSpec = definition.specs.any { it.matchesFile(source, specFile) }
                source.takeIf { containsSpec }
            }
        }
    }

    @JsonIgnore
    fun getCerts(resolver: RefOrValueResolver): List<Pair<ServerOrigin, HttpsConfiguration>> {
        return services.map { it.service.resolveElseThrow(resolver) }.flatMap { service ->
            service.definitions.map { it.definition }.flatMap { definition ->
                definition.specs.mapNotNull { specDefinition ->
                    val specPath = specDefinition.getSpecificationPath().lowercase()
                    val specType = if (specPath.endsWith(".wsdl")) SpecType.WSDL else SpecType.OPENAPI
                    val runOptions = getRunOptions(service, resolver, specType) ?: return@mapNotNull null
                    val runCert = (runOptions as? ConfigWithCert)?.cert?.resolveElseThrow(resolver) ?: return@mapNotNull null
                    val specId = specDefinition.getSpecificationId()
                    val baseUrl = runOptions.getServerOrigin(specId) ?: return@mapNotNull null
                    Pair(baseUrl, runCert)
                }
            }
        }
    }

    @JsonIgnore
    fun getFixturesCerts(
        resolver: RefOrValueResolver,
        specType: SpecType,
        configDirectory: File,
    ): CertRegistry {
        return services.fold(CertRegistry.empty()) { registry, entry ->
            val service = entry.service.resolveElseThrow(resolver)
            val runOptions = getRunOptions(service, resolver, specType) ?: return@fold registry
            val fixtures = (runOptions as? ConfigWithFixtures)?.fixtures ?: return@fold registry
            fixtures.addCertsTo(registry, resolver, configDirectory)
        }
    }

    fun withStubMode(resolver: SpecmaticConfigV3Resolver, strictMode: Boolean): MockServiceConfig {
        val settings = this.settings?.resolveElseThrow(resolver) ?: MockSettings()
        val updatedSettings = MockSettings(strictMode = strictMode).merge(settings)
        return this.copy(settings = RefOrValue.Value(updatedSettings))
    }

    fun withStubFilter(resolver: SpecmaticConfigV3Resolver, filter: String): MockServiceConfig {
        return copy(
            services = services.map { value ->
                val service = value.service.resolveElseThrow(resolver)
                val runOpts = service.runOptions?.resolveElseThrow(resolver) ?: MockRunOptions()
                val openApiRunOpts = runOpts.openapi ?: OpenApiMockConfig()
                val updatedOpenApiRunOpts = openApiRunOpts.copy(filter = filter)
                val updatedRunOpts = runOpts.copy(openapi = updatedOpenApiRunOpts)
                value.copy(service = RefOrValue.Value(service.copy(runOptions = RefOrValue.Value(updatedRunOpts))))
            }
        )
    }

    fun withGlobalDelay(resolver: SpecmaticConfigV3Resolver, delayInMilliseconds: Long): MockServiceConfig {
        val settings = this.settings?.resolveElseThrow(resolver) ?: MockSettings()
        val updatedSettings = MockSettings(delayInMilliseconds = delayInMilliseconds).merge(settings)
        return this.copy(settings = RefOrValue.Value(updatedSettings))
    }

    fun withMatchBranch(resolver: RefOrValueResolver, matchBranch: Boolean): MockServiceConfig {
        return copy(
            services = services.map { value ->
                val service = value.service.resolveElseThrow(resolver)
                val updatedDefinitions = service.definitions.map { wrappedDefinition ->
                    val definition = wrappedDefinition.definition
                    val source = definition.source.resolveElseThrow(resolver).withMatchBranch(matchBranch)
                    wrappedDefinition.copy(definition = definition.copy(source = RefOrValue.Value(source)))
                }
                value.copy(service = RefOrValue.Value(service.copy(definitions = updatedDefinitions)))
            }
        )
    }

    fun withCanonicalizedDefinitionFilesystemSources(resolver: RefOrValueResolver, workingDirectory: File): MockServiceConfig {
        return copy(
            services = services.map { value ->
                val updatedService = value.service
                    .resolveElseThrow(resolver)
                    .withCanonicalizedDefinitionFilesystemSources(resolver,workingDirectory)
                value.copy(service = RefOrValue.Value(updatedService))
            }
        )
    }

    fun withExamples(resolver: SpecmaticConfigV3Resolver, exampleDirectories: List<String>): MockServiceConfig {
        return copy(
            services = services.map { value ->
                val service = value.service.resolveElseThrow(resolver)
                val existingData = service.data ?: Data()
                val existingExamples = existingData.examples?.resolveElseThrow(resolver).orEmpty()
                val updatedExamples = existingExamples + RefOrValue.Value(ExampleDirectories(directories = exampleDirectories))
                value.copy(service = RefOrValue.Value(service.copy(data = existingData.copy(examples = RefOrValue.Value(updatedExamples)))))
            }
        )
    }

    @JsonIgnore
    fun getHooks(resolver: SpecmaticConfigV3Resolver): List<FileAssociation<Map<String, String>>> {
        val globalHooks = data?.adapters?.resolveElseThrow(resolver)?.hooks?.let { FileAssociation.Global(it) }
        val serviceHooks = services.asSequence().map { it.service.resolveElseThrow(resolver) }.flatMap { service ->
            val hooks = service.data?.adapters?.resolveElseThrow(resolver)?.hooks.orEmpty()
            service.definitions.asSequence().map { it.definition }.flatMap { definition ->
                val source = definition.source.resolveElseThrow(resolver)
                definition.specs.asSequence().map { specDef ->
                    val specFile = source.resolveSpecification(File(specDef.getSpecificationPath()))
                    FileAssociation.FileScoped(specFile, hooks)
                }
            }
        }
        return listOfNotNull(globalHooks) + serviceHooks
    }

    private fun mapService(
        index: Int,
        value: Value,
        configDirectory: File,
        mapper: ConfigPathMapper,
        resolver: RefOrValueResolver,
        sourceReferences: Map<String, SourceV3>,
    ): Value {
        val serviceMapper = mapper.child("services").child(index).child("service")
        return value.copy(
            service = value.service.mapValueOrReference(
                resolver = resolver,
                resolve = { ref, refResolver -> ref.resolveElseThrow<MockRunOptions, MockSettings>(refResolver) },
                transform = { service -> mapService(configDirectory, serviceMapper, sourceReferences, service) },
                transformReference = { service -> mapService(configDirectory, serviceMapper, sourceReferences, service, mapDefinitions = false) },
            )
        )
    }

    private fun mapService(
        configDirectory: File,
        serviceMapper: ConfigPathMapper,
        sourceReferences: Map<String, SourceV3>,
        service: CommonServiceConfig<MockRunOptions, MockSettings>,
        mapDefinitions: Boolean = true,
    ): CommonServiceConfig<MockRunOptions, MockSettings> {
        return service.copy(
            data = service.data?.mapPaths(serviceMapper.child("data"), configDirectory),
            runOptions = service.runOptions?.mapValue { it.mapPaths(serviceMapper.child("runOptions"), configDirectory) },
            definitions = if (mapDefinitions) {
                service.definitions.mapIndexed { definitionIndex, definition ->
                    definition.mapPaths(
                        configDirectory = configDirectory,
                        sourceReferences = sourceReferences,
                        mapper = serviceMapper.child("definitions").child(definitionIndex),
                    )
                }
            } else {
                service.definitions
            },
        )
    }
}
