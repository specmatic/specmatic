package io.specmatic.core.config

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import com.fasterxml.jackson.databind.node.ObjectNode
import io.ktor.network.tls.certificates.generateCertificate
import io.specmatic.core.APPLICATION_NAME_LOWER_CASE
import io.specmatic.core.log.logger
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files

@JsonDeserialize(using = KeyStoreConfiguration.Companion.KeyStoreConfigurationDeserializer::class)
@JsonIgnoreProperties("filePath", "directoryPath")
sealed interface KeyStoreConfiguration {
    val password: String?
    val alias: String?

    fun getFilePath(): String? = (this as? FileBasedConfig)?.file?.let(::File)?.canonicalPath
    fun getDirectoryPath(): String? = (this as? DirectoryBasedConfig)?.directory?.let(::File)?.canonicalPath

    fun overrideWith(other: KeyStoreConfiguration?): KeyStoreConfiguration

    data class FileBasedConfig(
        val file: String,
        override val password: String? = null,
        override val alias: String? = null
    ) : KeyStoreConfiguration {
        override fun overrideWith(other: KeyStoreConfiguration?): KeyStoreConfiguration {
            return when (other) {
                is FileBasedConfig -> copy(file = other.file, password = other.password ?: password, alias = other.alias ?: alias)
                is PartialConfig -> copy(password = other.password ?: password, alias = other.alias ?: alias)
                null -> this
                else -> other
            }
        }
    }

    data class DirectoryBasedConfig(
        val directory: String,
        override val password: String? = null,
        override val alias: String? = null
    ) : KeyStoreConfiguration {
        override fun overrideWith(other: KeyStoreConfiguration?): KeyStoreConfiguration {
            return when (other) {
                is DirectoryBasedConfig -> copy(directory = other.directory, password = other.password ?: password, alias = other.alias ?: alias)
                is PartialConfig -> copy(password = other.password ?: password, alias = other.alias ?: alias)
                null -> this
                else -> other
            }
        }
    }

    data class PartialConfig(override val password: String? = null, override val alias: String? = null): KeyStoreConfiguration {
        override fun overrideWith(other: KeyStoreConfiguration?): KeyStoreConfiguration {
            return when (other) {
                is FileBasedConfig -> other.copy(password = other.password ?: password, alias = other.alias ?: alias)
                is DirectoryBasedConfig -> other.copy(password = other.password ?: password, alias = other.alias ?: alias)
                is PartialConfig -> copy(password = other.password ?: password, alias = other.alias ?: alias)
                null -> this
            }
        }
    }

    companion object {
        class KeyStoreConfigurationDeserializer : JsonDeserializer<KeyStoreConfiguration>() {
            override fun deserialize(p: JsonParser, ctxt: DeserializationContext): KeyStoreConfiguration? {
                val node = p.codec.readTree<ObjectNode>(p)
                val fileNode = node.get("file")
                val dirNode = node.get("directory")
                val password = node.get("password")?.takeUnless { it.isNull }?.asText()
                val alias = node.get("alias")?.takeUnless { it.isNull }?.asText()

                val hasFile = fileNode != null && !fileNode.isNull
                val hasDirectory = dirNode != null && !dirNode.isNull
                if (!hasFile && !hasDirectory) {
                    ctxt.reportInputMismatch<KeyStoreConfiguration>(
                        KeyStoreConfiguration::class.java,
                        "Invalid keystore configuration: expected either 'file' or 'directory' to be set"
                    )
                }

                if (hasFile && hasDirectory) {
                    logger.log("Both 'file' and 'directory' are set for Keystore configuration, Preferring 'file'; please remove 'directory'")
                }

                return when {
                    hasFile -> FileBasedConfig(file = fileNode.asText(), password = password, alias = alias)
                    else -> DirectoryBasedConfig(directory = dirNode.asText(), password = password, alias = alias)
                }
            }
        }
    }
}

data class HttpsConfiguration(
    val keyStore: KeyStoreConfiguration? = null,
    val keyStorePassword: String? = null,
    val mtlsEnabled: Boolean? = null
) {
    fun mapPaths(location: ConfigPathMapper, configDirectory: File): HttpsConfiguration {
        return copy(keyStore = keyStore?.mapPaths(location.child("keyStore"), configDirectory))
    }

    internal fun resolveKeyStorePath(configDirectory: File): HttpsConfiguration =
        copy(
            keyStore = when (val store = keyStore) {
                is KeyStoreConfiguration.FileBasedConfig -> store.copy(file = configDirectory.resolve(store.file).path)
                is KeyStoreConfiguration.DirectoryBasedConfig -> store.copy(directory = configDirectory.resolve(store.directory).path)
                else -> store
            }
        )

    fun prepareListenerKeyStore() {
        val directory = keyStoreDir()?.let(::File)?.toPath() ?: return
        val keyStore = directory.resolve("$APPLICATION_NAME_LOWER_CASE.jks")
        if (!Files.exists(keyStore)) {
            Files.createDirectories(directory)
            val temporary = Files.createTempFile(directory, ".$APPLICATION_NAME_LOWER_CASE-", ".jks")
            try {
                generateCertificate(
                    temporary.toFile(),
                    jksPassword = keyStorePasswordOrDefault(),
                    keyAlias = keyStoreAliasOrDefault("proxy"),
                    keyPassword = keyPasswordOrDefault(),
                )
                try {
                    Files.move(temporary, keyStore)
                } catch (_: FileAlreadyExistsException) {
                    // Another recording already created the directory keystore.
                }
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }

    fun keyStoreFile(): String? = keyStore?.getFilePath()

    fun keyStoreDir(): String? = keyStore?.getDirectoryPath()

    fun keyStorePasswordOrDefault(): String = keyStorePassword ?: "forgotten"

    fun keyStoreAliasOrDefault(defaultSuffix: String): String = keyStore?.alias ?: "${APPLICATION_NAME_LOWER_CASE}$defaultSuffix"

    fun keyPasswordOrDefault(): String = keyStore?.password ?: "forgotten"

    @JsonIgnore
    fun isMtlsEnabled(): Boolean = mtlsEnabled == true

    fun overrideWith(other: HttpsConfiguration?): HttpsConfiguration {
        if (other == null) return this
        return this.copy(
            keyStorePassword = this.keyStorePassword ?: other.keyStorePassword,
            mtlsEnabled = this.mtlsEnabled ?: other.mtlsEnabled,
            keyStore = this.keyStore.nonNullElse(other.keyStore, KeyStoreConfiguration::overrideWith),
        )
    }

    companion object {
        data class HttpsFromOpts(
            val keyStoreFile: String? = null,
            val keyStoreDir: String? = null,
            val keyStorePassword: String? = null,
            val keyStoreAlias: String? = null,
            val keyPassword: String? = null
        )

        fun default(): HttpsConfiguration { return HttpsConfiguration() }

        fun from(opts: HttpsFromOpts): HttpsConfiguration {
            return HttpsConfiguration(
                keyStorePassword = opts.keyStorePassword,
                keyStore = when {
                    opts.keyStoreFile != null -> KeyStoreConfiguration.FileBasedConfig(file = opts.keyStoreFile, password = opts.keyPassword, alias = opts.keyStoreAlias)
                    opts.keyStoreDir != null -> KeyStoreConfiguration.DirectoryBasedConfig(directory = opts.keyStoreDir, password = opts.keyPassword, alias = opts.keyStoreAlias)
                    else -> KeyStoreConfiguration.PartialConfig(password = opts.keyPassword, alias = opts.keyStoreAlias)
                },
            )
        }
    }
}

private fun KeyStoreConfiguration.mapPaths(location: ConfigPathMapper, base: File): KeyStoreConfiguration = when (this) {
    is KeyStoreConfiguration.PartialConfig -> this
    is KeyStoreConfiguration.FileBasedConfig -> copy(file = location.child("file").map(file, base))
    is KeyStoreConfiguration.DirectoryBasedConfig -> copy(directory = location.child("directory").map(directory, base))
}
