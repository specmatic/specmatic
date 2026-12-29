plugins {
    id("java")
    kotlin("jvm")
    kotlin("plugin.serialization") version "2.4.21"
}

dependencies {
    implementation("io.specmatic.build-reporter:specmatic-reporter-min:${project.property("specmaticReporterVersion")}") {
        exclude(group = "commons-logging", module = "commons-logging")
        exclude(group = "io.swagger.parser.v3", module = "swagger-parser")
    }

    implementation("com.ezylang:EvalEx:3.8.0")
    implementation(project(":specmatic-core"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.13.0")
    implementation("org.assertj:assertj-core:3.27.7")

    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.1")

    implementation("org.junit.jupiter:junit-jupiter-engine:5.14.5")
    implementation("org.junit.jupiter:junit-jupiter-api:5.14.5")
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.14.5")

    implementation("io.ktor:ktor-client-core-jvm:${project.property("ktorVersion")}")
    implementation("io.ktor:ktor-client-cio-jvm:${project.property("ktorVersion")}")

    implementation("org.junit.platform:junit-platform-launcher:1.14.5")
    implementation("org.junit.platform:junit-platform-reporting:1.14.5")

    implementation("org.fusesource.jansi:jansi:2.4.3")

    /* Pinned Dependencies */

    // Reason: CVE-2026-113602 | Affected: < 2.6.1
    // Introduced by:
    // - com.jayway.jsonpath:json-path
    // - io.zenwave360:json-schema-ref-parser-jvm
    implementation("net.minidev:json-smart:2.6.1")
}
