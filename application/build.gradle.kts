import io.specmatic.gradle.checks.registerCommandLineExceptionHandlerCheck

plugins {
    id("java")
    kotlin("jvm")
    kotlin("plugin.serialization") version "2.3.21"
}

dependencies {
    implementation("io.specmatic.build-reporter:specmatic-reporter-min:${project.property("specmaticReporterVersion")}") {
        exclude(group = "commons-logging", module = "commons-logging")
        exclude(group = "io.swagger.parser.v3", module = "swagger-parser")
    }

    implementation("joda-time:joda-time:2.15.1")
    implementation("net.minidev:json-smart:2.6.1")

    implementation("com.ezylang:EvalEx:3.8.0")
    implementation("com.arakelian:java-jq:2.0.0")
    testImplementation("com.arakelian:java-jq:2.0.0")

    implementation("org.assertj:assertj-core:3.27.7")
    implementation("org.junit.jupiter:junit-jupiter-api:5.14.5")

    implementation("info.picocli:picocli:4.7.7")
    implementation("io.ktor:ktor-client-core-jvm:2.3.13")
    implementation("io.ktor:ktor-network-tls-jvm:2.3.13")
    implementation("io.ktor:ktor-network-tls-certificates-jvm:2.3.13")

    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.23.1")

    implementation("org.junit.platform:junit-platform-launcher:1.14.5")
    implementation("org.junit.platform:junit-platform-reporting:1.14.5")

    implementation("org.eclipse.jgit:org.eclipse.jgit:7.4.0.202509020913-r")
    implementation("org.eclipse.jgit:org.eclipse.jgit.ssh.apache:7.4.0.202509020913-r") {
        exclude(group = "org.apache.sshd", module = "sshd-osgi")
        exclude(group = "org.apache.sshd", module = "sshd-sftp")
    }
    implementation("org.apache.sshd:sshd-osgi:2.20.1")
    implementation("org.apache.sshd:sshd-sftp:2.20.1") {
        // These classes are already bundled in sshd-osgi.
        exclude(group = "org.apache.sshd", module = "sshd-common")
        exclude(group = "org.apache.sshd", module = "sshd-core")
    }

    implementation("org.apache.ant:ant-junit:1.10.18")

    implementation(project(":specmatic-core"))
    testImplementation(testFixtures(project(":specmatic-core")))
    implementation(project(":junit5-support"))
    implementation(project(":specmatic-mcp"))

    implementation("io.ktor:ktor-client-cio-jvm:2.3.13")
    implementation("io.swagger.parser.v3:swagger-parser:${project.property("swaggerParserVersion")}")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.11.0")
    implementation("io.modelcontextprotocol.sdk:mcp-core:1.1.4")
    implementation("io.modelcontextprotocol.sdk:mcp-json-jackson2:1.1.4")
    // MCP 1.1.4 still requests Reactor 3.7.0. Publish the patched version to Maven consumers.
    implementation("io.projectreactor:reactor-core:3.8.10")

    implementation("org.jetbrains.kotlin:kotlin-reflect:2.4.21")

    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.14.5")

    testImplementation("io.mockk:mockk-jvm:1.14.13")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("com.ginsberg:junit5-system-exit:2.0.3")
    testImplementation("org.junit.jupiter:junit-jupiter-api:5.14.5")
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.14.5")
    testImplementation("io.kotest:kotest-assertions-core-jvm:6.2.7")
}

val junit5SystemExitArgumentProvider = objects.newInstance<JUnit5SystemExitArgumentProvider>().apply {
    runtimeClasspath.from(configurations.getByName("testRuntimeClasspath"))
}

abstract class SpecmaticRuntimeClasspathArgumentProvider : CommandLineArgumentProvider {
    @get:Classpath
    abstract val runtimeClasspath: ConfigurableFileCollection

    override fun asArguments() = listOf("-Dspecmatic.mcp.runtimeClasspath=${runtimeClasspath.asPath}")
}

val specmaticRuntimeClasspathArgumentProvider = objects.newInstance<SpecmaticRuntimeClasspathArgumentProvider>().apply {
    runtimeClasspath.from(sourceSets.main.get().runtimeClasspath)
}

registerCommandLineExceptionHandlerCheck(
    sources = fileTree("src/main/kotlin") {
        include("**/*.kt")
    },
    allowlist = setOf(
        "src/main/kotlin/application/SpecmaticCommandLine.kt",
    ),
)

tasks.test {
    inputs.property("specmaticMcpE2eEnabled", providers.environmentVariable("SPECMATIC_MCP_E2E_ENABLED").orElse("true"))
    jvmArgumentProviders.add(junit5SystemExitArgumentProvider)
    jvmArgumentProviders.add(specmaticRuntimeClasspathArgumentProvider)
    providers.gradleProperty("specmaticMcpServerJar").orNull?.let { path ->
        val serverJar = rootProject.file(path)
        inputs.file(serverJar)
        systemProperty("specmatic.mcp.serverJar", serverJar.absolutePath)
    }
}
