plugins {
    id("java")
    id("java-test-fixtures")
    kotlin("jvm")
    kotlin("plugin.serialization") version "2.3.21"
}

dependencies {
    // Being explicitly added due a HIGH vulnerability GHSA-rwm7-x88c-3g2p, being pulled transitively
    // Remove and upgrade io.ktor:ktor-server-netty-jvm:2.3.13 once it has been updated
    val nettyVersion = "4.2.22.Final"
    implementation("io.netty:netty-transport-native-epoll:$nettyVersion")
    implementation("io.netty:netty-transport-native-kqueue:$nettyVersion")
    implementation("io.netty:netty-codec-http:$nettyVersion")
    implementation("io.netty:netty-codec-http2:$nettyVersion")
    implementation("io.netty:netty-handler:$nettyVersion")
    implementation("io.specmatic.build-reporter:specmatic-reporter-min:${project.property("specmaticReporterVersion")}") {
        exclude(group = "commons-logging", module = "commons-logging")
        exclude(group = "io.swagger.parser.v3", module = "swagger-parser")
    }
    implementation("joda-time:joda-time:2.15.1")
    implementation("net.minidev:json-smart:2.6.1")

    implementation("com.ezylang:EvalEx:3.8.0")
    implementation("org.apache.commons:commons-lang3:3.22.0")
    implementation("io.cucumber:gherkin:33.0.0")
    implementation("io.ktor:ktor-server-netty-jvm:2.3.13") {
        exclude(group = "io.netty", module = "netty-handler")
    }
    implementation("io.ktor:ktor-server-core-jvm:2.3.13")
    implementation("io.ktor:ktor-network-tls-certificates-jvm:2.3.13")
    implementation("io.ktor:ktor-client-core-jvm:2.3.13")
    implementation("io.ktor:ktor-client-apache-jvm:2.3.13")
    implementation("io.ktor:ktor-server-cors-jvm:2.3.13")
    implementation("io.ktor:ktor-server-double-receive-jvm:2.3.13")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:2.3.13")
    implementation("io.ktor:ktor-serialization-jackson-jvm:2.3.13") {
        exclude(group = "com.fasterxml.jackson.core", module = "jackson-databind")
        exclude(group = "com.fasterxml.jackson.module", module = "jackson-module-kotlin")
    }
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.23.1")
    implementation("com.jayway.jsonpath:json-path:2.10.0")

    implementation("io.zenwave360:json-schema-ref-parser-jvm:0.9.12")
    implementation("com.networknt:json-schema-validator:2.0.1")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.11.0")
    implementation("org.jetbrains.kotlin:kotlin-reflect:2.4.21")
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
    implementation("com.fasterxml.jackson.core:jackson-core:2.23.1")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.1")

    implementation("com.flipkart.zjsonpatch:zjsonpatch:0.4.16")

    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.1")

    implementation("io.swagger.parser.v3:swagger-parser:${project.property("swaggerParserVersion")}")
    // Swagger Parser pulls in Rhino 1.7.7.2 through its legacy converter.
    implementation("org.mozilla:rhino:1.7.15.1")

    implementation("dk.brics:automaton:1.12-4")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.14.5")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("org.junit.jupiter:junit-jupiter-api:5.14.5")
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.14.5")
    testImplementation("org.json:json:20261213")
    testImplementation("org.springframework:spring-web:6.2.18")
    testImplementation("io.mockk:mockk-jvm:1.14.13")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("io.ktor:ktor-client-mock-jvm:2.3.13")
    implementation("org.junit.platform:junit-platform-launcher:1.14.5")
}

configurations.implementation.configure {
    exclude(group = "commons-logging", module = "commons-logging")
}

configurations.testImplementation.configure {
    exclude(group = "commons-logging", module = "commons-logging")
    exclude(group = "org.springframework", module = "spring-jcl")
}
