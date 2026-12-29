plugins {
    id("java")
    id("java-test-fixtures")
    kotlin("jvm")
    kotlin("plugin.serialization") version "2.4.21"
}

dependencies {
    implementation("io.specmatic.build-reporter:specmatic-reporter-min:${project.property("specmaticReporterVersion")}") {
        exclude(group = "commons-logging", module = "commons-logging")
        exclude(group = "io.swagger.parser.v3", module = "swagger-parser")
    }

    implementation("com.ezylang:EvalEx:3.8.0")
    implementation("org.apache.commons:commons-lang3:3.22.0")
    implementation("io.cucumber:gherkin:43.1.2")
    implementation("io.ktor:ktor-server-netty-jvm:${project.property("ktorVersion")}")
    implementation("io.ktor:ktor-server-core-jvm:${project.property("ktorVersion")}")
    implementation("io.ktor:ktor-network-tls-certificates-jvm:${project.property("ktorVersion")}")
    implementation("io.ktor:ktor-client-core-jvm:${project.property("ktorVersion")}")
    implementation("io.ktor:ktor-client-apache-jvm:${project.property("ktorVersion")}")

    // The Apache HTTP client requires the JCL logging bridge.
    runtimeOnly("org.slf4j:jcl-over-slf4j:2.0.20")
    implementation("io.ktor:ktor-server-cors-jvm:${project.property("ktorVersion")}")
    implementation("io.ktor:ktor-server-double-receive-jvm:${project.property("ktorVersion")}")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:${project.property("ktorVersion")}")
    implementation("io.ktor:ktor-serialization-jackson-jvm:${project.property("ktorVersion")}")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.23.1")
    implementation("com.jayway.jsonpath:json-path:3.0.0")

    implementation("io.zenwave360:json-schema-ref-parser-jvm:0.9.14")
    implementation("com.networknt:json-schema-validator:2.0.8")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.13.0")
    implementation("org.jetbrains.kotlin:kotlin-reflect:2.4.21")
    implementation("com.fasterxml.jackson.core:jackson-core:2.23.1")

    implementation("com.flipkart.zjsonpatch:zjsonpatch:0.4.16")

    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.1")

    implementation("io.swagger.parser.v3:swagger-parser:${project.property("swaggerParserVersion")}")

    implementation("dk.brics:automaton:1.12-4")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.14.5")
    testImplementation("org.junit.jupiter:junit-jupiter-api:5.14.5")
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.14.5")
    testImplementation("org.json:json:20261213")
    testImplementation("org.springframework:spring-web:7.1.1")
    testImplementation("io.mockk:mockk-jvm:1.14.13")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("io.ktor:ktor-client-mock-jvm:${project.property("ktorVersion")}")
    implementation("org.junit.platform:junit-platform-launcher:1.14.5")

    /* Pinned Dependencies */

    // Reason: CVE-2026-113602 | Affected: < 2.6.1
    // Introduced by:
    // - com.jayway.jsonpath:json-path
    // - io.zenwave360:json-schema-ref-parser-jvm
    implementation("net.minidev:json-smart:2.6.1")

    // Reason: CVE-2025-66453 | Affected: < 1.7.14.1, 1.7.15, 1.8.0
    // Introduced by:
    // - io.swagger.parser.v3:swagger-parser
    implementation("org.mozilla:rhino:1.7.15.1")
}

configurations.implementation.configure {
    exclude(group = "commons-logging", module = "commons-logging")
}

configurations.testImplementation.configure {
    exclude(group = "commons-logging", module = "commons-logging")
    exclude(group = "org.springframework", module = "spring-jcl")
}
