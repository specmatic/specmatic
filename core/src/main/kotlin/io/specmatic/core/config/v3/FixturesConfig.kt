package io.specmatic.core.config.v3

import io.specmatic.core.CertRegistry
import io.specmatic.core.config.ConfigPathMapper
import io.specmatic.core.config.HttpsConfiguration
import io.specmatic.core.config.validation.ConfigValidationOutput
import io.specmatic.core.config.validation.ConfigValidationSeverity
import java.io.File
import java.net.URI

private const val WILDCARD_BASE_URL = "*"

data class FixturesConfig(
    val http: HttpFixturesConfig? = null,
) {
    fun validate(context: ValidationContext): List<ConfigValidationOutput> {
        return http?.validate(context.child("http")).orEmpty()
    }

    fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): FixturesConfig {
        return copy(http = http?.mapPaths(mapper.child("http"), configDirectory))
    }

    fun addCertsTo(
        registry: CertRegistry,
        resolver: RefOrValueResolver,
        configDirectory: File,
    ): CertRegistry {
        return http?.addCertsTo(registry, resolver, configDirectory) ?: registry
    }
}

data class HttpFixturesConfig(
    val certificates: List<FixtureCertificateConfig>? = null,
) {
    fun validate(context: ValidationContext): List<ConfigValidationOutput> {
        val entries = certificates.orEmpty()
        val seenKeys = mutableSetOf<String>()
        val certificatesContext = context.child("certificates")

        return buildList {
            entries.forEachIndexed { index, entry ->
                val entryContext = certificatesContext.child(index)
                addAll(entry.validate(entryContext))

                val duplicateKey = entry.normalizedKey()
                if (duplicateKey != null && !seenKeys.add(duplicateKey)) {
                    add(
                        entryContext.child("baseUrl").error(
                            severity = ConfigValidationSeverity.ERROR,
                            message = "Duplicate fixture certificate configuration for baseUrl '${entry.baseUrl.trim()}'",
                        )
                    )
                }
            }
        }
    }

    fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): HttpFixturesConfig {
        val certificatesMapper = mapper.child("certificates")
        return copy(
            certificates = certificates?.mapIndexed { index, entry ->
                entry.mapPaths(certificatesMapper.child(index), configDirectory)
            }
        )
    }

    fun addCertsTo(
        registry: CertRegistry,
        resolver: RefOrValueResolver,
        configDirectory: File,
    ): CertRegistry {
        return certificates.orEmpty().fold(registry) { acc, entry ->
            val cert = entry.clientCert.resolveElseThrow(resolver).resolveKeyStorePath(configDirectory)
            val trimmedBaseUrl = entry.baseUrl.trim()
            if (trimmedBaseUrl == WILDCARD_BASE_URL) {
                acc.plusWildCard(cert)
            } else {
                acc.plus(trimmedBaseUrl, cert)
            }
        }
    }
}

data class FixtureCertificateConfig(
    val baseUrl: String,
    val clientCert: RefOrValue<HttpsConfiguration>,
) {
    fun validate(context: ValidationContext): List<ConfigValidationOutput> {
        val baseUrlErrors = validateBaseUrl(context.child("baseUrl"))
        val certErrors = context.child("clientCert").check(
            reference = clientCert,
            resolve = { value, resolver -> value.resolveElseThrow(resolver) },
        )
        return baseUrlErrors + certErrors
    }

    fun mapPaths(mapper: ConfigPathMapper, configDirectory: File): FixtureCertificateConfig {
        return copy(
            clientCert = clientCert.mapValue { it.mapPaths(mapper.child("clientCert"), configDirectory) }
        )
    }

    internal fun normalizedKey(): String? {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed == WILDCARD_BASE_URL) return WILDCARD_BASE_URL
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) return null
        return "${uri.host.lowercase()}:${uri.port}"
    }

    private fun validateBaseUrl(context: ValidationContext): List<ConfigValidationOutput> {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) {
            return listOf(
                context.error(
                    severity = ConfigValidationSeverity.ERROR,
                    message = "Fixture certificate baseUrl must not be blank",
                )
            )
        }
        if (trimmed == WILDCARD_BASE_URL) {
            return emptyList()
        }

        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            return listOf(
                context.error(
                    severity = ConfigValidationSeverity.ERROR,
                    message = "Invalid fixture certificate baseUrl '$trimmed': ${e.message ?: e::class.simpleName}",
                )
            )
        }

        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) {
            return listOf(
                context.error(
                    severity = ConfigValidationSeverity.ERROR,
                    message = "Fixture certificate baseUrl '$trimmed' must be an https:// URL with a host or '$WILDCARD_BASE_URL'",
                )
            )
        }

        return emptyList()
    }
}
