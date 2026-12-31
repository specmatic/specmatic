import io.specmatic.gradle.extensions.RepoType

plugins {
    id("io.specmatic.gradle")
    id("base")
    id("com.asarkar.gradle.build-time-tracker") version "5.0.2"
}

subprojects {
    // Kotlin's publishing validation uses its own Bouncy Castle classpath.
    configurations.matching { it.name == "kotlinBouncyCastleConfiguration" }.configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.bouncycastle" && requested.version == "1.84") useVersion("1.87")
        }
    }

    plugins.withId("org.jetbrains.kotlin.jvm") {
        dependencies.constraints.add("implementation", "org.mozilla:rhino:1.7.15.1")
        dependencies.constraints.add("implementation", "com.google.guava:guava:33.8.0-jre") {
            because("Fixes GHSA-xxph-c9ww-hj94 in transitive Guava dependencies")
        }
    }

    repositories {
        mavenLocal()
        mavenCentral()
        maven {
            name = "sonatypeCentralSnapshots"
            url = uri("https://central.sonatype.com/repository/maven-snapshots/")
            mavenContent {
                snapshotsOnly()
            }
            content {
                includeGroup("io.specmatic.build-reporter")
            }
        }
        maven {
            name = "specmaticSnapshots"
            url = uri("https://repo.specmatic.io/snapshots")
        }
    }
}

specmatic {
    promotion {
        sourceMavenRepository("specmaticSnapshots", "https://repo.specmatic.io/snapshots")
        targetMavenRepository(
            "specmaticReleases",
            "https://repo.specmatic.io/releases",
            RepoType.PUBLISH_ALL
        )
        dockerImage("specmatic/specmatic-snapshots", "specmatic/specmatic")
        githubReleaseArtifacts("io.specmatic:specmatic-executable-all")
    }

    withOSSLibrary(project(":specmatic-core")) {
        generateVersionInfo()
        disableVulnScan()
        githubRelease()

        promote()
        publishTo("specmaticPrivate", "https://repo.specmatic.io/private", RepoType.PUBLISH_ALL)
        publishTo("specmaticSnapshots", "https://repo.specmatic.io/snapshots", RepoType.PUBLISH_ALL)
        publishTo("specmaticReleases", "https://repo.specmatic.io/releases", RepoType.PUBLISH_ALL)

        publish {
            pom {
                name = "Specmatic"
                description =
                    "Turn your contracts into executable specifications. Contract Driven Development - Collaboratively Design & Independently Deploy MicroServices & MicroFrontends. Latest version of this jar can be found at https://repo.specmatic.io/#/releases/"
                url = "https://specmatic.io"
                licenses {
                    license {
                        name = "MIT"
                        url = "https://github.com/specmatic/specmatic/blob/main/License.md"
                    }
                }
                developers {
                    developer {
                        id = "specmaticBuilders"
                        name = "Specmatic Builders"
                        email = "info@specmatic.io"
                    }
                }
                scm {
                    connection = "https://github.com/specmatic/specmatic"
                    url = "https://specmatic.io/"
                }
            }
        }
    }
    withOSSLibrary(project(":junit5-support")) {
        disableVulnScan()
        githubRelease()

        promote()
        publishTo("specmaticPrivate", "https://repo.specmatic.io/private", RepoType.PUBLISH_ALL)
        publishTo("specmaticSnapshots", "https://repo.specmatic.io/snapshots", RepoType.PUBLISH_ALL)
        publishTo("specmaticReleases", "https://repo.specmatic.io/releases", RepoType.PUBLISH_ALL)

        publish {
            pom {
                name = "SpecmaticJUnit5Support"
                description = "Specmatic JUnit 5 Support. Latest version of this jar can be found at https://repo.specmatic.io/#/releases/"
                url = "https://specmatic.io"
                licenses {
                    license {
                        name = "MIT"
                        url = "https://github.com/specmatic/specmatic/blob/main/License.md"
                    }
                }
                developers {
                    developer {
                        id = "specmaticBuilders"
                        name = "Specmatic Builders"
                        email = "info@specmatic.io"
                    }
                }
                scm {
                    connection = "https://github.com/specmatic/specmatic"
                    url = "https://specmatic.io/"
                }
            }
        }
    }
    withOSSApplicationLibrary(project(":specmatic-executable")) {
        mainClass = "application.SpecmaticApplication"
        githubRelease {
            addFile("unobfuscatedShadowJar", "specmatic.jar")
        }

        promote()
        publishTo("specmaticPrivate", "https://repo.specmatic.io/private", RepoType.PUBLISH_ALL)
        publishTo("specmaticSnapshots", "https://repo.specmatic.io/snapshots", RepoType.PUBLISH_ALL)
        publishTo("specmaticReleases", "https://repo.specmatic.io/releases", RepoType.PUBLISH_ALL)

        dockerBuild {
            imageName = "specmatic-snapshots"
            extraExecutableNames = listOf("specmatic")
            dockerOrgNames = listOf("specmatic")
        }

        publish {
            pom {
                name = "Specmatic Executable"
                description = "Command-line standalone executable jar for Specmatic. Latest version of this jar can be found at https://repo.specmatic.io/#/releases/"
                url = "https://specmatic.io"
                licenses {
                    license {
                        name = "MIT"
                        url = "https://github.com/specmatic/specmatic/blob/main/License.md"
                    }
                }
                developers {
                    developer {
                        id = "specmaticBuilders"
                        name = "Specmatic Builders"
                        email = "info@specmatic.io"
                    }
                }
                scm {
                    connection = "https://github.com/specmatic/specmatic"
                    url = "https://specmatic.io/"
                }
            }
        }
    }
    withOSSLibrary(project(":specmatic-mcp")) {
        disableVulnScan()
        githubRelease()

        promote()
        publishTo("specmaticPrivate", "https://repo.specmatic.io/private", RepoType.PUBLISH_ALL)
        publishTo("specmaticSnapshots", "https://repo.specmatic.io/snapshots", RepoType.PUBLISH_ALL)
        publishTo("specmaticReleases", "https://repo.specmatic.io/releases", RepoType.PUBLISH_ALL)

        publish {
            pom {
                name = "Specmatic"
                description =
                    "Turn your contracts into executable specifications. Contract Driven Development - Collaboratively Design & Independently Deploy MicroServices & MicroFrontends. Latest version of this jar can be found at https://repo.specmatic.io/#/releases/"
                url = "https://specmatic.io"
                licenses {
                    license {
                        name = "MIT"
                        url = "https://github.com/specmatic/specmatic/blob/main/License.md"
                    }
                }
                developers {
                    developer {
                        id = "specmaticBuilders"
                        name = "Specmatic Builders"
                        email = "info@specmatic.io"
                    }
                }
                scm {
                    connection = "https://github.com/specmatic/specmatic"
                    url = "https://specmatic.io/"
                }
            }
        }
    }

    withOSSLibrary(project(":conformance-tests")) {
        disableVulnScan()
        generateVersionInfo()
    }
}

subprojects {
    tasks.withType<Test> {
        systemProperty("specmatic.license.utilization.shipDisabled", "true")

        // Keep tests hermetic from any developer license at ~/.specmatic/specmatic-license.txt: point the
        // home-dir license loader (its documented "for test injection" hook) at a non-existent file so the
        // suite always resolves the OSS license, matching CI. Without this, an ENTERPRISE/TRIAL license on
        // the machine would make BCC tests emit an extra "Generating CTRF report" line and fail.
        systemProperty(
            "specmatic.db.file",
            project.layout.buildDirectory
                .file("non-existant.json")
                .get()
                .asFile
                .toString(),
        )
        systemProperty(
            "specmatic.license.file",
            project.layout.buildDirectory
                .file("non-existant.txt")
                .get()
                .asFile
                .toString(),
        )
        systemProperty("java.awt.headless", "true")

        // Regex-based generators can be memory-intensive in tests.
        maxHeapSize = "1g"
        forkEvery = 100
        maxParallelForks = if (System.getenv("GITHUB_WORKFLOW") != null) 2 else 4

        environment = System.getenv().filterKeys { it != "CI" && !it.startsWith("GITHUB_") }

        if (!System.getProperty("os.name").lowercase().contains("windows")) {
            // git can possibly hang becaose of local git config
            environment("GIT_CONFIG_GLOBAL", "/dev/null")
        }
    }
}
