package io.specmatic.test.fixtures

import io.specmatic.core.GeneratedScenarioOrigin
import io.specmatic.core.Scenario
import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.config.v3.components.runOptions.RunOptionType
import io.specmatic.reporter.model.SpecType

enum class FixtureScenarioType {
    POSITIVE,
    NEGATIVE,
    EXAMPLE;

    companion object {
        fun from(scenario: Scenario): FixtureScenarioType {
            if (scenario.isNegative) return NEGATIVE
            if (scenario.generatedFrom == GeneratedScenarioOrigin.EXAMPLE_ROW) return EXAMPLE
            return POSITIVE
        }
    }
}

data class FixtureExecutionMetadata(
    val scenarioType: FixtureScenarioType,
    val specmaticConfig: SpecmaticConfig = SpecmaticConfig(),
    val specType: SpecType? = null,
    val runOptionType: RunOptionType = RunOptionType.TEST,
) {
    companion object {
        fun from(
            testScenario: Scenario,
            specmaticConfig: SpecmaticConfig = SpecmaticConfig(),
            specType: SpecType? = null,
            runOptionType: RunOptionType = RunOptionType.TEST,
        ): FixtureExecutionMetadata {
            return FixtureExecutionMetadata(
                specmaticConfig = specmaticConfig,
                scenarioType = FixtureScenarioType.from(testScenario),
                specType = specType,
                runOptionType = runOptionType,
            )
        }
    }
}
