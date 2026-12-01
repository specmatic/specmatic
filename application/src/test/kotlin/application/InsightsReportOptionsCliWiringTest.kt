package application

import application.backwardCompatibility.BackwardCompatibilityCheckCommandV2
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import picocli.CommandLine
import java.nio.file.Path

class InsightsReportOptionsCliWiringTest {
    @TempDir
    lateinit var tempDir: Path

    private val arguments = arrayOf("--ci", "--repo-id", "repo-123", "--build-id", "build-456")

    @Test
    fun `test CLI binds Insights options`() {
        val command = TestCommand()
        val config = tempDir.resolve("specmatic.yaml").toFile().apply { writeText("version: 3\n") }

        CommandLine(command).parseArgs(*(arguments + arrayOf("--config", config.path)))

        assertThat(command.insightsReportOptions.ci).isTrue()
        assertThat(command.insightsReportOptions.repoId).isEqualTo("repo-123")
        assertThat(command.insightsReportOptions.buildId).isEqualTo("build-456")
        assertThat(command.insightsReportOptions.configPath).isEqualTo(config.path)
    }

    @Test
    fun `mock CLI binds Insights options`() {
        val command = StubCommand()
        val config = tempDir.resolve("specmatic.yaml").toFile().apply { writeText("version: 3\n") }

        CommandLine(command).parseArgs(*(arguments + arrayOf("--config", config.path)))

        assertThat(command.insightsReportOptions.ci).isTrue()
        assertThat(command.insightsReportOptions.repoId).isEqualTo("repo-123")
        assertThat(command.insightsReportOptions.buildId).isEqualTo("build-456")
        assertThat(command.insightsReportOptions.configPath).isEqualTo(config.path)
    }

    @Test
    fun `compare CLI binds Insights options`() {
        val command = CompareCommand()

        CommandLine(command).parseArgs("old.yaml", "new.yaml", *arguments)

        assertThat(command.insightsReportOptions.ci).isTrue()
        assertThat(command.insightsReportOptions.repoId).isEqualTo("repo-123")
        assertThat(command.insightsReportOptions.buildId).isEqualTo("build-456")
    }

    @Test
    fun `backward compatibility CLI binds Insights options`() {
        val command = BackwardCompatibilityCheckCommandV2()

        CommandLine(command).parseArgs(*arguments)

        assertThat(command.options.insightsReportOptions.ci).isTrue()
        assertThat(command.options.insightsReportOptions.repoId).isEqualTo("repo-123")
        assertThat(command.options.insightsReportOptions.buildId).isEqualTo("build-456")
    }
}
