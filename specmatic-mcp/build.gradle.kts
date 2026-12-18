plugins {
    id("java")
    kotlin("jvm")
}

dependencies {
    implementation(project(":specmatic-core"))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.11.0")
    implementation("io.ktor:ktor-client-core-jvm:2.3.13")
    implementation("io.ktor:ktor-client-cio-jvm:2.3.13")
    implementation("io.ktor:ktor-serialization-jackson-jvm:2.3.13") {
        exclude(group = "com.fasterxml.jackson.core", module = "jackson-databind")
        exclude(group = "com.fasterxml.jackson.module", module = "jackson-module-kotlin")
    }
    implementation("io.ktor:ktor-client-content-negotiation-jvm:2.3.13")

    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.23.0")
    implementation("com.fasterxml.jackson.core:jackson-core:2.23.0")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.0")

    implementation("org.junit.platform:junit-platform-launcher:1.14.5")
    implementation("org.junit.platform:junit-platform-reporting:1.14.5")
    implementation("org.junit.jupiter:junit-jupiter-api:5.14.5")
    implementation("org.junit.jupiter:junit-jupiter-engine:5.14.5")
    implementation("org.assertj:assertj-core:3.27.7")

    implementation("info.picocli:picocli:4.7.7")
    implementation("org.fusesource.jansi:jansi:2.4.3")
}
