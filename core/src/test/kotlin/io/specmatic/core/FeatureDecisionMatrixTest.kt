package io.specmatic.core

import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.pattern.*
import io.specmatic.core.utilities.Decision
import io.specmatic.core.utilities.Reasoning
import io.specmatic.core.value.EmptyString
import io.specmatic.core.value.StringValue
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.mock.ScenarioStub
import io.specmatic.reporter.model.SpecType
import io.specmatic.test.ContractTest
import io.specmatic.test.ScenarioAsTest
import io.specmatic.test.TestExecutionReason
import io.specmatic.test.TestExecutor
import io.specmatic.test.TestSkipReason
import io.specmatic.test.fixtures.FixtureExecutionMetadata
import io.specmatic.test.fixtures.FixtureScenarioType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class FeatureDecisionMatrixTest {
    private fun featureFromResourceOpenapi(resource: String): Feature {
        return OpenApiSpecification.fromFile("openapi/$resource").toFeature()
    }

    private fun Scenario.matchesOperationId(other: Scenario): Boolean = this.operationMetadata?.operationId == other.operationMetadata?.operationId
    private fun firstScenario(feature: Feature, status: Int, operationId: String? = null, hasExamples: Boolean? = null): Scenario {
        return feature.scenarios.first {
            it.httpResponsePattern.status == status &&
            (operationId == null || it.operationMetadata?.operationId == operationId) &&
            (hasExamples == null || it.hasExamples() == hasExamples)
        }
    }

    @Nested
    inner class ResiliencyModeTests {
        @Test
        fun `resiliency null should not generate negative scenarios and generative positive scenarios when no examples exist`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml")
            val scenario200 = firstScenario(feature, 200, hasExamples = false)
            val scenario400 = firstScenario(feature, 400, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario200, scenario400),
                scenarios = sequenceOf(Decision.execute(scenario200), Decision.execute(scenario400))
            ).toList()

            assertThat(generated).hasSize(3)
            val badRequest = generated.filter { it.context.isA4xxScenario() }
            assertThat(badRequest).hasSize(1).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Skip::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestSkipReason.GENERATIVE_DISABLED)
                assertThat(it.reasoning.otherReasons).containsExactly(TestSkipReason.EXAMPLES_REQUIRED)
            }

            val successRequest = generated.filter { it.context.isA2xxScenario() }
            assertThat(successRequest).hasSize(2).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Execute::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestExecutionReason.NO_EXAMPLE)
                assertThat(it.reasoning.otherReasons).isEmpty()
            }
        }

        @Test
        fun `resiliency none should not generate negative scenarios and not generative positive scenarios when examples exist`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").disableGenerativeTesting()
            val scenario200 = firstScenario(feature, 200, hasExamples = true)
            val scenario400 = firstScenario(feature, 400, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario200, scenario400),
                scenarios = sequenceOf(Decision.execute(scenario200), Decision.execute(scenario400))
            ).toList()

            assertThat(generated).hasSize(2)
            val badRequest = generated.filter { it.context.isA4xxScenario() }
            assertThat(badRequest).hasSize(1).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Skip::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestSkipReason.GENERATIVE_DISABLED)
                assertThat(it.reasoning.otherReasons).containsExactly(TestSkipReason.EXAMPLES_REQUIRED)
            }

            val successRequest = generated.filter { it.context.isA2xxScenario() }
            assertThat(successRequest).hasSize(1).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Execute::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestExecutionReason.HAS_EXAMPLE)
                assertThat(it.reasoning.otherReasons).isEmpty()
            }
        }

        @Test
        fun `resiliency all should generate negative scenarios and positive scenarios`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").enableGenerativeTesting()
            val scenario200 = firstScenario(feature, 200, hasExamples = false)
            val scenario400 = firstScenario(feature, 400, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario200, scenario400),
                scenarios = sequenceOf(Decision.execute(scenario200), Decision.execute(scenario400))
            ).toList()

            assertThat(generated).hasSize(6)
            val badRequest = generated.filter { it.context.isNegative }
            assertThat(badRequest).hasSize(4).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Execute::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestExecutionReason.NEGATIVE_GENERATION_ENABLED)
                assertThat(it.reasoning.otherReasons).isEmpty()
            }

            val successRequest = generated.filter { !it.context.isNegative }
            assertThat(successRequest).hasSize(2).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Execute::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestExecutionReason.POSITIVE_GENERATION_ENABLED)
                assertThat(it.reasoning.otherReasons).isEmpty()
            }
        }

        @Test
        fun `resiliency positive only should generate positive scenarios when no examples exist`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").enableGenerativeTesting(onlyPositive = true)
            val scenario200 = firstScenario(feature, 200, hasExamples = false)
            val scenario400 = firstScenario(feature, 400, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario200, scenario400),
                scenarios = sequenceOf(Decision.execute(scenario200), Decision.execute(scenario400))
            ).toList()

            assertThat(generated).hasSize(3)
            val badRequest = generated.filter { it.context.isA4xxScenario() }
            assertThat(badRequest).hasSize(1).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Skip::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestSkipReason.GENERATIVE_DISABLED)
                assertThat(it.reasoning.otherReasons).containsExactly(TestSkipReason.EXAMPLES_REQUIRED)
            }

            val successRequest = generated.filter { it.context.isA2xxScenario() }
            assertThat(successRequest).hasSize(2).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Execute::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestExecutionReason.POSITIVE_GENERATION_ENABLED)
                assertThat(it.reasoning.otherReasons).isEmpty()
            }
        }

        @Test
        fun `resiliency positive only should generate positive scenarios when examples exist marking them appropriately`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").enableGenerativeTesting(onlyPositive = true)
            val scenario200 = firstScenario(feature, 200, hasExamples = true)
            val scenario400 = firstScenario(feature, 400, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario200, scenario400),
                scenarios = sequenceOf(Decision.execute(scenario200), Decision.execute(scenario400))
            ).toList()

            assertThat(generated).hasSize(3)
            val badRequest = generated.filter { it.context.isA4xxScenario() }
            assertThat(badRequest).hasSize(1).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Skip::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestSkipReason.GENERATIVE_DISABLED)
                assertThat(it.reasoning.otherReasons).containsExactly(TestSkipReason.EXAMPLES_REQUIRED)
            }

            val successRequest = generated.filter { it.context.isA2xxScenario() }
            val (example, positiveGeneration) = successRequest
            assertThat(successRequest).hasSize(2)
            assertThat(example).isInstanceOf(Decision.Execute::class.java)
            assertThat(example.reasoning.mainReason).isEqualTo(TestExecutionReason.HAS_EXAMPLE)
            assertThat(example.reasoning.otherReasons).isEmpty()

            assertThat(positiveGeneration).isInstanceOf(Decision.Execute::class.java)
            assertThat(positiveGeneration.reasoning.mainReason).isEqualTo(TestExecutionReason.POSITIVE_GENERATION_ENABLED)
            assertThat(positiveGeneration.reasoning.otherReasons).containsExactly(TestExecutionReason.HAS_EXAMPLE)
        }

        @Test
        fun `should not duplicate 4xx strict mode example required with the amount of 2xx scenarios`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").copy(strictMode = true)
            val scenario200 = firstScenario(feature, 200, hasExamples = false)
            val scenario400 = firstScenario(feature, 400, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario200, scenario200, scenario400),
                scenarios = sequenceOf(Decision.execute(scenario200), Decision.execute(scenario200), Decision.execute(scenario400))
            ).toList()

            assertThat(generated).hasSize(3)
            val badRequest = generated.filter { it.context.isA4xxScenario() }
            assertThat(badRequest).hasSize(1).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Skip::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestSkipReason.GENERATIVE_DISABLED)
                assertThat(it.reasoning.otherReasons).containsExactly(TestSkipReason.EXAMPLES_REQUIRED_STRICT_MODE)
            }
        }

        @Test
        fun `should not duplicate 4xx strict mode example required with the amount of 2xx scenarios with resiliency`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").copy(strictMode = true).enableGenerativeTesting()
            val scenario200 = firstScenario(feature, 200, hasExamples = false)
            val scenario400 = firstScenario(feature, 400, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario200, scenario200, scenario400),
                scenarios = sequenceOf(Decision.execute(scenario200), Decision.execute(scenario200), Decision.execute(scenario400))
            ).toList()

            assertThat(generated).hasSize(3)
            val badRequest = generated.filter { it.context.isA4xxScenario() }
            assertThat(badRequest).hasSize(1).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Skip::class.java)
                assertThat(it.reasoning.mainReason).isEqualTo(TestSkipReason.EXAMPLES_REQUIRED_STRICT_MODE)
                assertThat(it.reasoning.otherReasons).isEmpty()
            }
        }
    }

    @Nested
    inner class StrictModeTests {
        @Test
        fun `strict mode should skip 2xx scenarios without examples with strict violation`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").copy(strictMode = true)
            val scenario = firstScenario(feature, 200, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            assertThat(generated).hasSize(1)
            val skip = generated.single() as Decision.Skip
            assertThat(skip.reasoning.mainReason).isEqualTo(TestSkipReason.noExamples2xxAnd400(true))
            assertThat(skip.reasoning.otherReasons).isEmpty()
        }

        @Test
        fun `strict mode with resiliency none should mark 400 without examples as generative disabled with strict detail`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").copy(strictMode = true).disableGenerativeTesting()
            val scenario = firstScenario(feature, 400, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            assertThat(generated).hasSize(1)
            val skip = generated.single() as Decision.Skip<*>
            assertThat(skip.reasoning.mainReason).isEqualTo(TestSkipReason.GENERATIVE_DISABLED)
            assertThat(skip.reasoning.otherReasons).containsExactly(TestSkipReason.noExamples2xxAnd400(true))
        }

        @Test
        fun `strict mode should keep non-2xx non-400 no-example skips as no-examples violation`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").copy(strictMode = true)
            val scenario = firstScenario(feature, 500, hasExamples = false)
            val secondScenario = firstScenario(feature, 404, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario, secondScenario),
                scenarios = sequenceOf(Decision.execute(scenario), Decision.execute(secondScenario))
            ).toList()

            assertThat(generated).hasSize(2).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Skip::class.java); it as Decision.Skip
                assertThat(it.reasoning.mainReason).isEqualTo(TestSkipReason.noExamplesNon2xxAndNon400())
                assertThat(it.reasoning.otherReasons).isEmpty()
            }
        }
    }

    @Nested
    inner class PositiveScenarioTests {
        @Test
        fun `example-backed and schema-backed 2xx scenarios should execute with explicit reasoning`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").disableGenerativeTesting()
            val exampleScenario = firstScenario(feature, 200, hasExamples = true)
            val schemaScenario = firstScenario(feature, 200, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(exampleScenario, schemaScenario),
                scenarios = sequenceOf(Decision.execute(exampleScenario), Decision.execute(schemaScenario))
            ).toList()

            assertThat(generated).hasSize(3).allSatisfy { decision ->
                assertThat(decision).isInstanceOf(Decision.Execute::class.java)
                assertThat(decision.context.isNegative).isFalse()
            }

            val exampleDecision = generated.single { it.context.matchesOperationId(exampleScenario) }
            assertThat(exampleDecision).isInstanceOf(Decision.Execute::class.java); exampleDecision as Decision.Execute
            assertThat(exampleDecision.value.value.generatedFrom).isEqualTo(GeneratedScenarioOrigin.EXAMPLE_ROW)
            assertThat(exampleDecision.reasoning.mainReason).isEqualTo(TestExecutionReason.HAS_EXAMPLE)
            assertThat(exampleDecision.reasoning.otherReasons).isEmpty()

            val schemaDecisions = generated.filter { it.context.matchesOperationId(schemaScenario) }
            assertThat(schemaDecisions).hasSize(2).allSatisfy { schemaDecision ->
                assertThat(schemaDecision).isInstanceOf(Decision.Execute::class.java); schemaDecision as Decision.Execute
                assertThat(schemaDecision.value.value.generatedFrom).isEqualTo(GeneratedScenarioOrigin.MUTATION)
                assertThat(schemaDecision.reasoning.mainReason).isEqualTo(TestExecutionReason.NO_EXAMPLE)
                assertThat(schemaDecision.reasoning.otherReasons).isEmpty()
            }
        }

        @Test
        fun `one literal example is classified as example among positive and negative mutations`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml").enableGenerativeTesting()
            val scenario = firstScenario(feature, 200, hasExamples = true)
            val generatedDecisions = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            val skipDecisions = generatedDecisions.filterIsInstance<Decision.Skip<Scenario>>()
            val executeDecisions = generatedDecisions.filterIsInstance<Decision.Execute<ReturnValue<Scenario>, Scenario>>()

            val executeScenarios = executeDecisions.map { it.value.value }
            val exampleScenarios = executeScenarios.filter {
                FixtureExecutionMetadata.from(it).scenarioType == FixtureScenarioType.EXAMPLE
            }

            assertThat(skipDecisions).isEmpty()
            assertThat(exampleScenarios).hasSize(1)
            assertThat(executeScenarios).anySatisfy { assertThat(it.isNegative).isTrue() }
            assertThat(executeScenarios).anySatisfy { assertThat(it.isNegative).isFalse() }
            assertThat(executeScenarios.filter { it.isNegative }).allSatisfy {
                assertThat(it.generatedFrom).isEqualTo(GeneratedScenarioOrigin.MUTATION)
            }

            val literalExampleRequest = exampleScenarios.single().generateHttpRequest()
            assertThat(literalExampleRequest.method).isEqualTo("GET")
            assertThat(literalExampleRequest.path).isEqualTo("/matrix")
            assertThat(literalExampleRequest.queryParams.asMap()).isEqualTo(mapOf("type" to "case1"))
        }

        @Test
        fun `an external example with only a method and path is classified as a literal example`() {
            val feature = OpenApiSpecification.fromYAML(
            """
            openapi: 3.0.3
            info:
              title: Health
              version: 1.0.0
            paths:
              /health:
                get:
                  responses:
                    '200':
                      description: OK
            """.trimIndent(),
            "health.yaml"
            ).toFeature()

            val row = ScenarioStub(HttpRequest("GET", "/health"), HttpResponse(200, emptyMap())).toRow()
            val scenario = feature.scenarios.single()
            assertThat(row.isEmpty()).isTrue()

            val generated = scenario.newBasedOn(row, feature.flagsBased).single().value
            assertThat(generated.generateHttpRequest().let { it.method to it.path }).isEqualTo("GET" to "/health")
            assertThat(FixtureExecutionMetadata.from(generated)).isEqualTo(FixtureExecutionMetadata(FixtureScenarioType.EXAMPLE))
        }

        @Test
        fun `one partial example is classified as example after its missing request key is filled`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml")
            val originalScenario = firstScenario(feature, 200, hasExamples = true)
            val example = originalScenario.examples.single().rows.single()
            val partialScenario = originalScenario.copy(
                httpRequestPattern = originalScenario.httpRequestPattern.copy(
                    headersPattern = originalScenario.httpRequestPattern.headersPattern.copy(
                        pattern = mapOf("X-Filled" to ExactValuePattern(StringValue("filled")))
                    )
                ),
                examples = listOf(originalScenario.examples.single().copy(rows = listOf(example.copy(isPartial = true))))
            )
            val generativeFeature = feature.copy(scenarios = listOf(partialScenario)).enableGenerativeTesting()
            val generated = generativeFeature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(partialScenario),
                scenarios = sequenceOf(Decision.execute(partialScenario))
            ).filterIsInstance<Decision.Execute<ReturnValue<Scenario>, Scenario>>()
                .map { it.value.value }
                .toList()

            val exampleScenarios = generated.filter {
                FixtureExecutionMetadata.from(it).scenarioType == FixtureScenarioType.EXAMPLE
            }

            assertThat(exampleScenarios).hasSize(1)
            val generatedExampleRequest = exampleScenarios.single().generateHttpRequest()
            assertThat(generatedExampleRequest.queryParams.asMap()).isEqualTo(mapOf("type" to "case1"))
            assertThat(generatedExampleRequest.headers).containsEntry("X-Filled", "filled")
        }

        @Test
        fun `example-backed 400 scenarios should execute with has-example reasoning`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml")
            val scenario = firstScenario(feature, 400, hasExamples = true)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            assertThat(generated).hasSize(1)
            val decision = generated.single() as Decision.Execute
            assertThat(decision.value.value.generatedFrom).isEqualTo(GeneratedScenarioOrigin.EXAMPLE_ROW)
            assertThat(decision.reasoning.mainReason).isEqualTo(TestExecutionReason.HAS_EXAMPLE)
            assertThat(decision.reasoning.otherReasons).isEmpty()
        }

        @Test
        fun `example-backed 404 scenarios should execute with has-example reasoning`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml")
            val scenario = firstScenario(feature, 404, hasExamples = true)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            assertThat(generated).hasSize(1)
            val decision = generated.single() as Decision.Execute
            assertThat(decision.value.value.generatedFrom).isEqualTo(GeneratedScenarioOrigin.EXAMPLE_ROW)
            assertThat(decision.reasoning.mainReason).isEqualTo(TestExecutionReason.HAS_EXAMPLE)
            assertThat(decision.reasoning.otherReasons).isEmpty()
        }

        @Test
        fun `example-backed 500 scenarios should execute with has-example reasoning`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml")
            val scenario = firstScenario(feature, 500, hasExamples = true)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            assertThat(generated).hasSize(1)
            val decision = generated.filterIsInstance<Decision.Execute<ReturnValue<Scenario>, Scenario>>().first()
            assertThat(decision.value.value.generatedFrom).isEqualTo(GeneratedScenarioOrigin.EXAMPLE_ROW)
            assertThat(decision.reasoning.mainReason).isEqualTo(TestExecutionReason.HAS_EXAMPLE)
            assertThat(decision.reasoning.otherReasons).isEmpty()
        }

        @Test
        fun `non-2xx non-400 scenarios without examples should be skipped with no-examples violation`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml")
            val scenario = firstScenario(feature, 500, hasExamples = false)
            val secondScenario = firstScenario(feature, 404, hasExamples = false)
            val generated = feature.generateContractTestScenariosWithDecision(
                originalScenarios = listOf(scenario, secondScenario),
                scenarios = sequenceOf(Decision.execute(scenario), Decision.execute(secondScenario))
            ).toList()

            assertThat(generated).hasSize(2).allSatisfy {
                assertThat(it).isInstanceOf(Decision.Skip::class.java); it as Decision.Skip
                assertThat(it.reasoning.mainReason).isEqualTo(TestSkipReason.noExamplesNon2xxAndNon400())
                assertThat(it.reasoning.otherReasons).isEmpty()
            }
        }
    }

    @Nested
    inner class NegativeGenerationTests {
        @Test
        fun `negative generation should only execute scenarios with explicit negative reasoning`() {
            val feature = featureFromResourceOpenapi("feature_decision_matrix.yaml")
            val generated = feature.negativeTestScenariosWithDecision(
                scenarios = feature.scenarios.asSequence().map { Decision.execute(it) },
                originalScenarios = feature.scenarios
            ).toList()

            assertThat(generated).hasSize(8).allSatisfy { decision ->
                assertThat(decision).isInstanceOf(Decision.Execute::class.java)
                assertThat(decision.context.isNegative).isTrue()
                assertThat(decision.reasoning.mainReason).isEqualTo(TestExecutionReason.NEGATIVE_GENERATION_ENABLED)
                assertThat(decision.reasoning.otherReasons).isEmpty()
            }
        }

        @Test
        fun `negative generation should skip scenarios without examples in strict mode`() {
            val feature = featureFromResourceOpenapi("has_400_example_for_stub.yaml").copy(strictMode = true)
            val scenario = feature.scenarios.first { it.httpResponsePattern.status == 200 }
            val generated = feature.negativeTestScenariosWithDecision(
                scenarios = sequenceOf(Decision.execute(scenario)),
                originalScenarios = listOf(scenario)
            ).toList()

            assertThat(generated).hasSize(0)
        }

        @Test
        fun `negative generation should stop when bad request or default scenarios are filtered out of the original scenario list`() {
            val fullFeature = featureFromResourceOpenapi("feature_decision_matrix.yaml")
            val successScenario = fullFeature.scenarios.first { it.httpResponsePattern.status == 200 }
            val badRequestScenario = fullFeature.scenarios.first { it.matchesOperationId(successScenario) && it.status == 400 }

            val feature = fullFeature.copy(scenarios = listOf(successScenario))
            val generatedWithBadRequestFilteredOut = feature.negativeTestScenariosWithDecision(
                scenarios = sequenceOf(Decision.execute(successScenario)),
                originalScenarios = listOf(successScenario, badRequestScenario)
            ).toList()

            assertThat(generatedWithBadRequestFilteredOut).isEmpty()
        }

        @Test
        fun `negative generation should still execute when 2xx is filtered but matching 400 is available`() {
            val fullFeature = featureFromResourceOpenapi("feature_decision_matrix.yaml")
            val successScenario = fullFeature.scenarios.first { it.httpResponsePattern.status == 200 }
            val badRequestScenario = fullFeature.scenarios.first { it.matchesOperationId(successScenario) && it.status == 400 }

            val feature = fullFeature.copy(scenarios = listOf(badRequestScenario))
            val generated = feature.negativeTestScenariosWithDecision(
                originalScenarios = listOf(successScenario, badRequestScenario),
                scenarios = sequenceOf(
                    Decision.Skip(context = successScenario, reasoning = Reasoning(mainReason = TestSkipReason.noExamples2xxAnd400(true))),
                    Decision.execute(badRequestScenario)
                ),
            ).toList()

            assertThat(generated).isNotEmpty()
            assertThat(generated).allSatisfy { decision ->
                assertThat(decision).isInstanceOf(Decision.Execute::class.java)
                assertThat(decision.context.isNegative).isTrue()
                assertThat(decision.reasoning.mainReason).isEqualTo(TestExecutionReason.NEGATIVE_GENERATION_ENABLED)
            }
        }

        @Test
        fun `negative generation should not execute when matching 400 is filtered out`() {
            val fullFeature = featureFromResourceOpenapi("feature_decision_matrix.yaml")
            val successScenario = fullFeature.scenarios.first { it.httpResponsePattern.status == 200 }
            val badRequestScenario = fullFeature.scenarios.first { it.matchesOperationId(successScenario) && it.status == 400 }

            val feature = fullFeature.copy(scenarios = listOf(successScenario))
            val generated = feature.negativeTestScenariosWithDecision(
                originalScenarios = listOf(successScenario, badRequestScenario),
                scenarios = sequenceOf(
                    Decision.Skip(
                        context = successScenario,
                        reasoning = Reasoning(mainReason = TestSkipReason.noExamples2xxAnd400(true))
                    ),
                    Decision.Skip(
                        context = badRequestScenario,
                        reasoning = Reasoning(mainReason = TestSkipReason.noExamples2xxAnd400(true))
                    )
                ),
            ).toList()

            assertThat(generated).isEmpty()
        }
    }

    @Nested
    inner class PositiveResponseExpectationTests {
        private val json = Scenario(
            name = "JSON",
            specType = SpecType.OPENAPI,
            protocol = SpecmaticProtocol.HTTP,
            httpRequestPattern = HttpRequestPattern(
                method = "GET",
                httpPathPattern = buildHttpPathPattern("/products"),
                headersPattern = HttpHeadersPattern(mapOf(ACCEPT to ExactValuePattern(StringValue("*/*")))),
            ),
            httpResponsePattern = HttpResponsePattern(
                status = 200,
                headersPattern = HttpHeadersPattern(contentType = "application/json"),
            ),
        )

        private val xml = json.copy(
            name = "XML",
            httpResponsePattern = json.httpResponsePattern.copy(
                headersPattern = HttpHeadersPattern(contentType = "application/xml"),
            ),
        )

        private val feature = Feature(
            name = "products",
            scenarios = listOf(json, xml),
            protocol = SpecmaticProtocol.HTTP,
        )

        @Test
        fun `retains alternative responses when only the JSON test is selected`() {
            val selectedFeature = feature.copy(scenarios = listOf(json))
            val decisions = selectedFeature.generateContractTestsWithDecision(
                originalScenarios = feature.scenarios,
                scenarios = sequenceOf(Decision.execute(json)),
            ).toList()

            val test = (decisions.single() as Decision.Execute).value as ScenarioAsTest
            assertThat(test.scenario.responseExpectations?.responsesByStatus?.get(200)?.map { it.responseContentType })
                .containsExactly("application/json", "application/xml")
        }

        @Test
        fun `uses shared Accept compatibility when associating responses`() {
            val accept = "application/json;q=0, */*;q=1"
            val request = json.httpRequestPattern.copy(headersPattern = HttpHeadersPattern(mapOf(ACCEPT to ExactValuePattern(StringValue(accept)))))
            val jsonWithAccept = json.copy(httpRequestPattern = request)
            val acceptedXml = xml.copy(httpRequestPattern = request)

            val tests = feature.copy(scenarios = listOf(jsonWithAccept, acceptedXml)).generateContractTests().toList()
            assertThat(tests.map { it.scenario.responseContentType }).containsExactly("application/json", "application/xml")
            assertThat(tests).allSatisfy { test ->
                assertThat(test.scenario.responseExpectations?.responsesByStatus?.get(200)?.map { it.responseContentType })
                    .containsExactly("application/json", "application/xml")
            }
        }

        @Test
        fun `status-only non-2xx example retains its declared response representation`() {
            val json500 = json.copy(
                httpResponsePattern = json.httpResponsePattern.copy(status = 500),
                examples = listOf(
                    Examples(rows = listOf(Row(name = "status-only", responseExample = HttpResponse(status = 500, headers = emptyMap(), body = EmptyString))))
                ),
            )

            val xml500 = xml.copy(httpResponsePattern = xml.httpResponsePattern.copy(status = 500))
            val tests = Feature(name = "server errors", scenarios = listOf(json500, xml500), protocol = SpecmaticProtocol.HTTP)
                .generateContractTests()
                .toList()

            assertThat(tests).hasSize(1)
            assertThat(tests.single().scenario.status).isEqualTo(500)
            assertThat(tests.single().scenario.exampleRow?.responseExample).isNotNull

            val test = tests.single()
            assertThat(test.scenario.responseExpectations).isNull()

            val matchingResponse = test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse =
                    HttpResponse(500, headers = mapOf(CONTENT_TYPE to "application/json"))
            })
            val otherRepresentation = test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse =
                    HttpResponse(500, headers = mapOf(CONTENT_TYPE to "application/xml"))
            })

            assertThat(matchingResponse.result.isSuccess()).isTrue()
            assertThat(otherRepresentation.result.isSuccess()).isFalse()
        }
    }

    @Nested
    inner class AcceptCompatibilityTests {
        @Test
        fun `compatible accept should stay executable with original reasoning`() {
            val scenario = Scenario(
                name = "compatible accept",
                specType = SpecType.OPENAPI,
                protocol = SpecmaticProtocol.HTTP,
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    headersPattern = HttpHeadersPattern(mapOf(ACCEPT to ExactValuePattern(StringValue("application/json"))))
                ),
                httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/json")),
            )

            val feature = Feature(scenarios = listOf(scenario), name = "accept-compatible", protocol = SpecmaticProtocol.HTTP)
            val generated = feature.generateContractTestsWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            assertThat(generated).hasSize(1)
            val decision = generated.single()
            assertThat(decision).isInstanceOf(Decision.Execute::class.java)
            assertThat(decision.reasoning.mainReason).isEqualTo(TestExecutionReason.NO_EXAMPLE)
            assertThat(decision.reasoning.otherReasons).isEmpty()
        }

        @Test
        fun `incompatible accept enum with examples should produce one execute and one accept mismatch skip`() {
            val scenario = Scenario(
                specType = SpecType.OPENAPI,
                protocol = SpecmaticProtocol.HTTP,
                name = "example-backed accept mismatch",
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    headersPattern = HttpHeadersPattern(mapOf(ACCEPT to EnumPattern(values = listOf(StringValue("application/json"), StringValue("application/xml")))))
                ),
                httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/json")),
                examples = listOf(Examples(columnNames = listOf("id"), rows = listOf(Row(columnNames = listOf("id"), values = listOf("123"))))),
            )

            val feature = Feature(scenarios = listOf(scenario), name = "accept-mismatch", protocol = SpecmaticProtocol.HTTP)
            val generated = feature.generateContractTestsWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            assertThat(generated).hasSize(2)
            val execute = generated.filterIsInstance<Decision.Execute<ContractTest, Scenario>>().single()
            val executeTestScenario = (execute.value as ScenarioAsTest).scenario
            assertThat(executeTestScenario.httpRequestPattern.headersPattern.pattern.getValue(ACCEPT)).isEqualTo(ExactValuePattern(StringValue("application/json")))
            assertThat(execute.reasoning.mainReason).isEqualTo(TestExecutionReason.HAS_EXAMPLE)
            assertThat(execute.reasoning.otherReasons).isEmpty()

            val skip = generated.filterIsInstance<Decision.Skip<Scenario>>().single()
            assertThat(skip.context.httpRequestPattern.headersPattern.pattern.getValue(ACCEPT)).isEqualTo(ExactValuePattern(StringValue("application/xml")))
            assertThat(skip.reasoning).isEqualTo(Reasoning(mainReason = TestSkipReason.ACCEPT_MISMATCH))
        }

        @ParameterizedTest
        @ValueSource(ints = [400, 406])
        fun `executes an explicit client error example with its incompatible Accept header`(status: Int) {
            val scenario = Scenario(
                specType = SpecType.OPENAPI,
                protocol = SpecmaticProtocol.HTTP,
                name = "explicit client error",
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    headersPattern = HttpHeadersPattern(mapOf(ACCEPT to StringPattern())),
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = status,
                    headersPattern = HttpHeadersPattern(contentType = "application/json"),
                ),
                examples = listOf(Examples(columnNames = listOf(ACCEPT), rows = listOf(
                    Row(columnNames = listOf(ACCEPT), values = listOf("text/plain")),
                ))),
            )
            val feature = Feature(scenarios = listOf(scenario), name = "not-acceptable", protocol = SpecmaticProtocol.HTTP)

            val tests = feature.generateContractTests().toList()

            assertThat(tests).hasSize(1)
            val result = tests.single().runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.headers.getCaseInsensitive(ACCEPT)?.value).isEqualTo("text/plain")
                    return HttpResponse(status, body = EmptyString, headers = mapOf(CONTENT_TYPE to "application/json"))
                }
            })
            assertThat(result.result).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `incompatible exact accept without examples should be skipped without any trace`() {
            val scenario = Scenario(
                specType = SpecType.OPENAPI,
                protocol = SpecmaticProtocol.HTTP,
                name = "no-example accept mismatch",
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    headersPattern = HttpHeadersPattern(mapOf(ACCEPT to ExactValuePattern(StringValue("application/xml"))))
                ),
                httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/json")),
            )

            val feature = Feature(scenarios = listOf(scenario), name = "accept-mismatch-no-example", protocol = SpecmaticProtocol.HTTP)
            val generated = feature.generateContractTestsWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            assertThat(generated).isEmpty()
        }

        @Test
        fun `string accept should normalize to response content type during execution`() {
            val scenario = Scenario(
                specType = SpecType.OPENAPI,
                protocol = SpecmaticProtocol.HTTP,
                name = "normalize accept to content type",
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    headersPattern = HttpHeadersPattern(mapOf(ACCEPT to StringPattern()))
                ),
                httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/json")),
            )

            val feature = Feature(scenarios = listOf(scenario), name = "accept-normalization", protocol = SpecmaticProtocol.HTTP)
            val generated = feature.generateContractTestsWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            assertThat(generated).hasSize(1)
            val decision = generated.single() as Decision.Execute
            assertThat(decision.reasoning.mainReason).isEqualTo(TestExecutionReason.NO_EXAMPLE)
            assertThat(decision.reasoning.otherReasons).isEmpty()

            val result = decision.value.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.headers.getCaseInsensitive(ACCEPT)?.value).isEqualTo("application/json")
                    return HttpResponse(200, body = EmptyString, headers = mapOf(CONTENT_TYPE to "application/json"))
                }
            })
            assertThat(result.result).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `string accept should normalize to wildcard when response content type is unknown`() {
            val scenario = Scenario(
                specType = SpecType.OPENAPI,
                protocol = SpecmaticProtocol.HTTP,
                name = "wildcard accept normalization",
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    headersPattern = HttpHeadersPattern(mapOf(ACCEPT to StringPattern()))
                ),
                httpResponsePattern = HttpResponsePattern(status = 200),
            )

            val feature = Feature(scenarios = listOf(scenario), name = "accept-wildcard", protocol = SpecmaticProtocol.HTTP)
            val generated = feature.generateContractTestsWithDecision(
                originalScenarios = listOf(scenario),
                scenarios = sequenceOf(Decision.execute(scenario))
            ).toList()

            assertThat(generated).hasSize(1)
            val decision = generated.single() as Decision.Execute
            assertThat(decision.reasoning.mainReason).isEqualTo(TestExecutionReason.NO_EXAMPLE)
            assertThat(decision.reasoning.otherReasons).isEmpty()

            val sentAcceptValues = mutableListOf<String?>()
            val result = decision.value.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    sentAcceptValues.add(request.headers.getCaseInsensitive(ACCEPT)?.value)
                    return HttpResponse(200)
                }
            })

            assertThat(result.result).isInstanceOf(Result.Success::class.java)
            assertThat(sentAcceptValues).contains("*/*")
        }
    }
}
