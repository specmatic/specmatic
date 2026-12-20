package io.specmatic.core

import io.specmatic.core.config.HttpsConfiguration
import io.specmatic.core.config.v3.ServerOrigin
import io.specmatic.stub.normalizeHost
import java.net.URI

private sealed interface HostPortIdentifier {
    data class Matching(val host: String, val port: Int): HostPortIdentifier
    data object WildCard: HostPortIdentifier
}

class CertRegistry private constructor(private val certificates: List<Pair<HostPortIdentifier, HttpsConfiguration>>) {
    private fun groupedCertificatesOrException(): Map<HostPortIdentifier, HttpsConfiguration> {
        val groupedCerts = certificates.distinct().groupBy({ it.first }, { it.second })
        val conflicts = groupedCerts.filterValues { it.distinct().size > 1 }.map { (identifier, certs) -> "$identifier -> ${certs.size} certificates" }
        if (conflicts.isNotEmpty()) {
            throw IllegalArgumentException(
                buildString {
                    appendLine("Multiple certificates found for the same host/port:")
                    conflicts.forEach { appendLine(" - $it") }
                }
            )
        }

        return groupedCerts.mapValues { (_, certs) -> certs.single() }
    }

    fun toKeyDataRegistry(transform: (HttpsConfiguration) -> KeyData?): KeyDataRegistry {
        val keyData = groupedCertificatesOrException().mapValues { (_, cert) -> transform(cert) }
        return keyData.entries.fold(KeyDataRegistry.empty()) { acc, (identifier, keyData) ->
            if (keyData == null) return@fold acc
            when (identifier) {
                is HostPortIdentifier.Matching -> acc.plus(identifier.host, identifier.port, keyData)
                else -> acc.plusWildCard(keyData)
            }
        }
    }

    fun toIncomingMtlsRegistry(): IncomingMtlsRegistry {
        return groupedCertificatesOrException().entries.fold(IncomingMtlsRegistry.empty()) { acc, (identifier, cert) ->
            when (identifier) {
                is HostPortIdentifier.Matching -> acc.plus(identifier.host, identifier.port, cert.isMtlsEnabled())
                else -> acc.plusWildCard(cert.isMtlsEnabled())
            }
        }
    }

    fun plus(serverOrigin: ServerOrigin, cert: HttpsConfiguration): CertRegistry {
        return when (serverOrigin) {
            is ServerOrigin.BaseUrl -> plus(serverOrigin.baseUrl, cert)
            is ServerOrigin.NetworkAddress -> plus(serverOrigin.host, serverOrigin.port, cert)
        }
    }

    fun plus(baseUrl: String, cert: HttpsConfiguration): CertRegistry {
        val uri = try {
            if ("://" in baseUrl) URI(baseUrl)
            else URI("scheme://$baseUrl")
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid host/port: $baseUrl", e)
        }
        return plus(uri.host, uri.port, cert)
    }

    fun plus(host: String, port: Int, cert: HttpsConfiguration): CertRegistry {
        val entry = Pair(HostPortIdentifier.Matching(normalizeHost(host), port), cert)
        return CertRegistry(certificates.plus(entry))
    }

    fun plusWildCard(cert: HttpsConfiguration): CertRegistry {
        val entry = Pair(HostPortIdentifier.WildCard, cert)
        return CertRegistry(certificates.plus(entry))
    }

    companion object { fun empty(): CertRegistry = CertRegistry(emptyList()) }
}

class KeyDataRegistry private constructor(private val keyData: Map<HostPortIdentifier, KeyData>) {
    fun hasAny(): Boolean = keyData.isNotEmpty()

    fun plus(host: String, port: Int, entry: KeyData): KeyDataRegistry {
        val identifier = HostPortIdentifier.Matching(normalizeHost(host), port)
        return KeyDataRegistry(keyData + (identifier to entry))
    }

    fun plusWildCard(keyData: KeyData): KeyDataRegistry = KeyDataRegistry(this.keyData + (HostPortIdentifier.WildCard to keyData))

    fun plusWildCardIfEmpty(block: () -> KeyData?): KeyDataRegistry {
        if (this.keyData.isNotEmpty()) return this
        val keyData = block() ?: return this
        return empty().plusWildCard(keyData)
    }

    fun get(host: String, port: Int): KeyData? {
        val identifier = HostPortIdentifier.Matching(normalizeHost(host), port)
        return keyData[identifier] ?: keyData[HostPortIdentifier.WildCard]
    }

    companion object { fun empty(): KeyDataRegistry = KeyDataRegistry(emptyMap()) }
}

class IncomingMtlsRegistry private constructor(private val mtlsLookup: Map<HostPortIdentifier, Boolean>) {
    fun plus(host: String, port: Int, enabled: Boolean): IncomingMtlsRegistry {
        val identifier = HostPortIdentifier.Matching(normalizeHost(host), port)
        return IncomingMtlsRegistry(mtlsLookup + (identifier to enabled))
    }

    fun plusWildCard(enabled: Boolean): IncomingMtlsRegistry {
        return IncomingMtlsRegistry(mtlsLookup + (HostPortIdentifier.WildCard to enabled))
    }

    fun get(host: String, port: Int): Boolean {
        val identifier = HostPortIdentifier.Matching(normalizeHost(host), port)
        return mtlsLookup[identifier] ?: mtlsLookup[HostPortIdentifier.WildCard] ?: false
    }

    companion object { fun empty(): IncomingMtlsRegistry = IncomingMtlsRegistry(emptyMap()) }
}
