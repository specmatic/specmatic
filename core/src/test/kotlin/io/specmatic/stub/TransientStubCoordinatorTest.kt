package io.specmatic.stub

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpQueryParamPattern
import io.specmatic.core.HttpResponse
import io.specmatic.core.HttpResponsePattern
import io.specmatic.core.HttpRequestPattern
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.Scenario
import io.specmatic.core.buildHttpPathPattern
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.pattern.NumberPattern
import io.specmatic.core.pattern.QueryParameterScalarPattern
import io.specmatic.core.pattern.StringPattern
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.NumberValue
import io.specmatic.core.value.StringValue
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.mock.ScenarioStub
import io.specmatic.reporter.model.SpecType
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

class TransientStubCoordinatorTest {
    private val request = HttpRequest("GET", "/orders")

    @Nested
    inner class ResponsePreparation {
        @ParameterizedTest
        @ValueSource(booleans = [false, true])
        fun `transient preflight leaves custom matcher for actual full and partial matching`(partial: Boolean) {
            val request = HttpRequest("GET", "/orders")
            val response = HttpResponse(status = 200, body = StringValue("matched"))

            val matcherCalls = AtomicInteger()
            val utilizationCalls = AtomicInteger()
            val requestPattern = request.toPattern()

            val scenarioStub = if (partial) {
                ScenarioStub(partial = ScenarioStub(request = request, response = response), stubToken = "one-shot")
            } else {
                ScenarioStub(request = request, response = response, stubToken = "one-shot")
            }

            val stubData = HttpStubData(
                response = response,
                resolver = Resolver(),
                scenarioStub = scenarioStub,
                requestType = requestPattern,
                responsePattern = HttpResponsePattern(response),
            )

            val candidateList = ThreadSafeListOfStubs(mutableListOf(stubData), emptyMap())
            mockkObject(HttpStubMatcherFactory.Companion)
            try {
                every { HttpStubMatcherFactory.load() } returns HttpStubMatcherFactory {
                    object : HttpStubMatcher {
                        override fun matches(httpRequest: HttpRequest): Result {
                            matcherCalls.incrementAndGet()
                            return Result.Success()
                        }

                        override fun utilize(): Boolean {
                            utilizationCalls.incrementAndGet()
                            return true
                        }
                    }
                }

                assertThat(candidateList.hasPotentialTransientMatch(request)).isTrue()
                assertThat(matcherCalls).hasValue(0)
                assertThat(utilizationCalls).hasValue(0)

                val expectations = HttpExpectations(static = mutableListOf(), transient = mutableListOf(stubData))
                val servedResponse = expectations.withMatchingStub(request) { it.response }.first

                assertThat(servedResponse).isEqualTo(response)
                assertThat(matcherCalls).hasValue(1)
                assertThat(utilizationCalls).hasValue(1)
                assertThat(expectations.transientStubCount).isZero()
            } finally {
                unmockkObject(HttpStubMatcherFactory.Companion)
            }
        }

        @ParameterizedTest
        @ValueSource(ints = [200, 400, 401, 405, 415, 422])
        fun `partial preflight checks authored fields regardless of response status`(status: Int) {
            val requestPattern = HttpRequestPattern(
                method = "GET",
                httpPathPattern = buildHttpPathPattern("/orders"),
                httpQueryParamPattern = HttpQueryParamPattern(
                    mapOf("page" to QueryParameterScalarPattern(NumberPattern())),
                ),
            )

            val response = HttpResponse(status = status, body = StringValue("matched"))
            val authoredRequest = HttpRequest("GET", "/orders", queryParametersMap = mapOf("page" to "1"))
            val stub = HttpStubData(
                response = response,
                resolver = Resolver(),
                requestType = requestPattern,
                responsePattern = HttpResponsePattern(response),
                scenarioStub = ScenarioStub(
                    stubToken = "one-shot",
                    partial = ScenarioStub(request = authoredRequest, response = response),
                ),
            )

            val candidates = ThreadSafeListOfStubs(mutableListOf(stub), emptyMap())
            assertThat(candidates.hasPotentialTransientMatch(authoredRequest)).isTrue()
            assertThat(candidates.hasPotentialTransientMatch(
                HttpRequest("GET", "/orders", queryParametersMap = mapOf("page" to "2")),
            )).isFalse()
        }

        @Test
        fun `transient serving uses a response-filled copy and utilization receives the queued instance`() {
            val originalRequest = HttpRequest("GET", "/orders/(ID:number)")
            val runningRequest = HttpRequest("GET", "/orders/42")
            val partialResponse = HttpResponse(status = 200, body = StringValue("$(ID)"))
            val queuedStub = responseReadyTransientStub(
                response = partialResponse,
                originalRequest = originalRequest,
                responsePattern = HttpResponsePattern(status = 200, body = NumberPattern()),
            )

            val expectations = spyk(HttpExpectations(static = mutableListOf(), transient = mutableListOf(queuedStub)))
            var preparedStub: HttpStubData? = null
            val responseForServing = expectations.withMatchingStub(runningRequest) {
                preparedStub = it
                it.response
            }.first

            assertThat(responseForServing).isNotNull
            assertThat(responseForServing).isNotSameAs(partialResponse)
            assertThat(responseForServing)
                .isEqualTo(
                    HttpResponse(
                        status = 200,
                        headers = mapOf("Content-Type" to "text/plain"),
                        body = NumberValue(42)
                    ),
                )

            assertThat(preparedStub).isNotSameAs(queuedStub)
            assertThat(expectations.transientStubCount).isZero()
            assertThat(queuedStub.response).isEqualTo(partialResponse)
            assertThat(preparedStub?.response).isEqualTo(responseForServing)
            verify(exactly = 1) { expectations.utilizeMock(match { it === queuedStub }) }
        }

        @Test
        fun `a transient candidate with missing substitution data falls through without consuming that candidate`() {
            val originalRequest = HttpRequest("GET", "/orders/(ID:number)")
            val runningRequest = HttpRequest("GET", "/orders/42")
            val validStub = responseReadyTransientStub(
                token = "valid",
                originalRequest = originalRequest,
                response = HttpResponse(status = 200, body = StringValue("$(ID)")),
                responsePattern = HttpResponsePattern(status = 200, body = NumberPattern()),
            )

            val missingData = JSONObjectValue(
                mapOf(
                    "lookupData" to JSONObjectValue(
                        mapOf("dictionary" to JSONObjectValue()),
                    ),
                ),
            )

            val missingDataStub = responseReadyTransientStub(
                data = missingData,
                token = "missing-data",
                originalRequest = originalRequest,
                responsePattern = HttpResponsePattern(status = 200, body = StringPattern()),
                response = HttpResponse(status = 200, body = StringValue("$(lookupData.dictionary[MISSING_VAR].message)")),
            )

            val registrations = mutableListOf(missingDataStub, validStub)
            val expectations = spyk(HttpExpectations(static = mutableListOf(), transient = registrations))
            val responseForServing = expectations.withMatchingStub(runningRequest) { it.response }.first
            assertThat(responseForServing)
                .isEqualTo(
                    HttpResponse(
                        status = 200,
                        body = NumberValue(42),
                        headers = mapOf("Content-Type" to "text/plain"),
                    ),
                )

            assertThat(registrations).singleElement().isSameAs(missingDataStub)
            verify(exactly = 1) { expectations.utilizeMock(match { it === validStub }) }
            verify(exactly = 0) { expectations.utilizeMock(match { it === missingDataStub }) }
        }
    }

    @Nested
    inner class TransactionBoundary {
        @Test
        fun `an unrelated static request proceeds while a transient response is being built`() {
            val transientRequest = HttpRequest("POST", "/orders")
            val staticRequest = HttpRequest("GET", "/health")

            val expectations = HttpExpectations(
                transient = mutableListOf(transientStub(request = transientRequest)),
                static = mutableListOf(transientStub(request = staticRequest, token = null)),
            )

            val firstEntered = CountDownLatch(1)
            val allowFirstToFinish = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val first = executor.submit(Callable {
                    expectations.withMatchingStub(transientRequest) {
                        firstEntered.countDown()
                        allowFirstToFinish.await(5, SECONDS)
                        "first"
                    }.first
                })

                assertThat(firstEntered.await(5, SECONDS)).isTrue()
                val unrelated = executor.submit(Callable {
                    getHttpResponse(
                        strictMode = false,
                        features = emptyList(),
                        httpRequest = staticRequest,
                        httpExpectations = expectations,
                    )
                })

                assertThat(unrelated.get(200, MILLISECONDS)).isInstanceOf(FoundStubbedResponse::class.java)
                allowFirstToFinish.countDown()
                assertThat(first.get(5, SECONDS)).isEqualTo("first")
            } finally {
                executor.shutdownNow()
            }
        }

        @Test
        fun `the response builder consumes a transient mock after construction`() {
            val stub = transientStub()
            val expectations = HttpExpectations(
                static = mutableListOf(),
                transient = mutableListOf(stub),
            )

            val result = getHttpResponse(
                strictMode = false,
                httpRequest = request,
                features = emptyList(),
                httpExpectations = expectations,
            )

            assertThat(result).isInstanceOf(FoundStubbedResponse::class.java)
            assertThat(expectations.transientStubCount).isZero()
        }

        @Test
        @DisabledOnOs(OS.WINDOWS)
        fun `an external response failure does not utilize a transient mock`() {
            val response = HttpResponse(status = 200, body = "ok").copy(externalisedResponseCommand = "echo invalid")
            val expectations = HttpExpectations(static = mutableListOf(), transient = mutableListOf(transientStub(response)))
            assertThatThrownBy {
                getHttpResponse(
                    httpRequest = request,
                    features = emptyList(),
                    httpExpectations = expectations,
                    strictMode = false,
                )
            }

            assertThat(expectations.transientStubCount).isEqualTo(1)
        }

        @Test
        fun `the selected static mock is utilized once after response construction`() {
            val expectations = spyk(HttpExpectations(static = mutableListOf(transientStub(token = null))))
            val result = getHttpResponse(
                strictMode = false,
                httpRequest = request,
                features = emptyList(),
                httpExpectations = expectations,
            )

            assertThat(result).isInstanceOf(FoundStubbedResponse::class.java)
            verify(exactly = 1) { expectations.utilizeMock(any()) }
        }

        @Test
        fun `the selected dynamic mock is utilized once after response construction`() {
            val registeredStub = spyk(transientStub(token = null))
            val expectations = spyk(HttpExpectations(static = mutableListOf()))

            expectations.addDynamic(
                stub = registeredStub.scenarioStub!!,
                expectation = Result.Success() to registeredStub,
            )

            val result = getHttpResponse(
                strictMode = false,
                httpRequest = request,
                features = emptyList(),
                httpExpectations = expectations,
            )

            assertThat(result).isInstanceOf(FoundStubbedResponse::class.java)
            verify(exactly = 1) { expectations.utilizeMock(any()) }
        }
    }

    @Nested
    inner class StatefulMatcherProgression {
        @Test
        fun `a committed one-shot stateful transient cannot be matched by a waiting request`() {
            val matchEnteredBySecondRequest = CountDownLatch(1)
            val allowFirstResponse = CountDownLatch(1)
            val matcher = fakeStatefulMatcher(
                initialCount = 1,
                onMatch = { count ->
                    if (count == 0) matchEnteredBySecondRequest.countDown()
                },
            )

            val expectations = HttpExpectations(mutableListOf(), mutableListOf(matcher.stub))
            val executor = Executors.newFixedThreadPool(2)
            try {
                val first = executor.submit(Callable {
                    expectations.withMatchingStub(
                        httpRequest = request,
                        onMatch = {
                            allowFirstResponse.await(5, SECONDS)
                            "first"
                        },
                    ).first
                })

                matcher.firstMatchEntered.await(5, SECONDS)
                val second = executor.submit(Callable {
                    expectations.withMatchingStub(request) { "second" }.first
                })

                assertThat(matchEnteredBySecondRequest.await(200, MILLISECONDS)).isFalse()
                allowFirstResponse.countDown()

                assertThat(first.get(5, SECONDS)).isEqualTo("first")
                assertThat(second.get(5, SECONDS)).isNull()
                assertThat(matcher.committedCount()).isZero()
                assertThat(matchEnteredBySecondRequest.await(5, SECONDS)).isTrue()
            } finally {
                executor.shutdownNow()
            }
        }

        @Test
        fun `an abandoned staged match is rolled back by the next request`() {
            val matcher = fakeStatefulMatcher(initialCount = 1)
            val expectations = HttpExpectations(mutableListOf(), mutableListOf(matcher.stub))

            assertThatThrownBy {
                expectations.withMatchingStub(request) { throw ContractException("abandoned response") }
            }.isInstanceOf(ContractException::class.java)

            assertThat(
                expectations.withMatchingStub(httpRequest = request, onMatch = { "response" }).first,
            ).isEqualTo("response")
            assertThat(matcher.committedCount()).isZero()
        }

        @Test
        fun `successive requests consume a stateful transient countdown in order`() {
            val matcher = fakeStatefulMatcher(initialCount = 2)
            val expectations = HttpExpectations(mutableListOf(), mutableListOf(matcher.stub))

            assertThat(
                expectations.withMatchingStub(httpRequest = request, onMatch = { "first" }).first
            ).isEqualTo("first")

            assertThat(matcher.committedCount()).isEqualTo(1)
            assertThat(
                expectations.withMatchingStub(httpRequest = request, onMatch = { "second" }).first
            ).isEqualTo("second")

            assertThat(matcher.committedCount()).isZero()
            assertThat(
                expectations.withMatchingStub(httpRequest = request, onMatch = { "third" }).first
            ).isNull()
        }
    }

    @Nested
    inner class CanonicalRegistrationState {
        @Test
        fun `a waiting one-shot request cannot serve a stale transient registration`() {
            val expectations = HttpExpectations(static = mutableListOf(), transient = mutableListOf(transientStub()))

            val firstEntered = CountDownLatch(1)
            val allowFirstToFinish = CountDownLatch(1)
            val secondEntered = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val first = executor.submit(Callable {
                    expectations.withMatchingStub(
                        httpRequest = request,
                        onMatch = {
                            firstEntered.countDown()
                            allowFirstToFinish.await(5, SECONDS)
                            "first"
                        },
                    ).first
                })

                assertThat(firstEntered.await(5, SECONDS)).isTrue()
                val second = executor.submit(Callable {
                    expectations.withMatchingStub(request) {
                        secondEntered.countDown()
                        "second"
                    }.first
                })

                assertThat(secondEntered.await(200, MILLISECONDS)).isFalse()
                allowFirstToFinish.countDown()

                assertThat(first.get(5, SECONDS)).isEqualTo("first")
                assertThat(second.get(5, SECONDS)).isNull()
                assertThat(expectations.transientStubCount).isZero()
            } finally {
                executor.shutdownNow()
            }
        }

        @Test
        fun `waiting matching re-reads canonical registrations instead of a stale view`() {
            val stub = transientStub()
            val canonical = ThreadSafeListOfStubs(mutableListOf(stub), emptyMap())
            val staleView = canonical.stubAssociatedTo(
                urlPath = "",
                baseUrl = "http://localhost:8080",
                defaultBaseUrl = "http://localhost:8080",
            )

            canonical.remove(stub)
            val result = TransientStubCoordinator(
                transactionLock = Any(),
                canonicalRoot = canonical,
                freshCandidateView = {
                    canonical.stubAssociatedTo(
                        urlPath = "",
                        baseUrl = "http://localhost:8080",
                        defaultBaseUrl = "http://localhost:8080",
                    )
                },
            ).withMatchingTransientStub<String>(request, staleView) {
                error("the consumed registration must not be matched")
            }

            assertThat(result).isNull()
        }

        @Test
        fun `independent associated views serialize consumption of one transient registration`() {
            val stub = transientStub()
            val expectations = HttpExpectations(static = mutableListOf(), transient = mutableListOf(stub))
            val associatedExpectations = List(2) {
                expectations.associatedTo(
                    urlPath = "/orders",
                    baseUrl = "http://localhost:8080",
                    defaultBaseUrl = "http://localhost:8080",
                )
            }

            val bothRequestsAreReady = CyclicBarrier(2)
            val executor = Executors.newFixedThreadPool(2)
            val selections = try {
                associatedExpectations.map { expectationsForRequest ->
                    executor.submit(Callable {
                        bothRequestsAreReady.await(5, SECONDS)
                        expectationsForRequest.withMatchingStub(request) { it }.first
                    })
                }.map { it.get(5, SECONDS) }
            } finally {
                executor.shutdownNow()
            }

            assertThat(selections.filterNotNull()).hasSize(1)
            assertThat(selections.filterNotNull().single()).isNotSameAs(stub)
            assertThat(expectations.transientStubCount).isZero
        }

        @Test
        fun `removing a selected equal registration removes that registration by identity`() {
            val first = transientStub()
            val second = first.copy()
            val expectations = spyk(HttpExpectations(
                static = mutableListOf(),
                transient = mutableListOf(first, second),
            ))

            val selected = expectations.withMatchingStub(httpRequest = request, onMatch = { it }).first
            assertThat(selected).isNotSameAs(second)
            verify(exactly = 1) { expectations.utilizeMock(match { it === second }) }
            assertThat(expectations.transientStubCount).isEqualTo(1)

            val nextSelected = expectations.withMatchingStub(request, onMatch = { it }).first
            assertThat(nextSelected).isNotSameAs(first)
            verify(exactly = 1) { expectations.utilizeMock(match { it === first }) }
            assertThat(expectations.transientStubCount).isZero()
        }

        @Test
        fun `utilizing a registration appearing twice consumes one occurrence at a time`() {
            val stub = transientStub()
            val expectations = spyk(HttpExpectations(
                static = mutableListOf(),
                transient = mutableListOf(stub, stub),
            ))

            assertThat(expectations.withMatchingStub(request) { it }.first).isNotSameAs(stub)
            assertThat(expectations.transientStubCount).isEqualTo(1)

            assertThat(expectations.withMatchingStub(request) { it }.first).isNotSameAs(stub)
            verify(exactly = 2) { expectations.utilizeMock(match { it === stub }) }
            assertThat(expectations.transientStubCount).isZero()
        }
    }

    private fun transientStub(
        response: HttpResponse = HttpResponse(status = 200, body = "ok"),
        token: String? = "transient",
        request: HttpRequest = this@TransientStubCoordinatorTest.request
    ): HttpStubData {
        return HttpStubData(
            response = response,
            resolver = Resolver(),
            requestType = request.toPattern(),
            responsePattern = HttpResponsePattern(response),
            scenarioStub = ScenarioStub(request = request, response = response, stubToken = token),
        )
    }

    private fun responseReadyTransientStub(
        response: HttpResponse,
        token: String = "transient",
        originalRequest: HttpRequest,
        responsePattern: HttpResponsePattern,
        data: JSONObjectValue = JSONObjectValue(),
    ): HttpStubData {
        val requestPattern = originalRequest.toPattern()
        val scenario = Scenario(
            name = "Transient response preparation fixture",
            httpRequestPattern = requestPattern,
            httpResponsePattern = responsePattern,
            protocol = SpecmaticProtocol.HTTP,
            specType = SpecType.OPENAPI,
        )

        return HttpStubData(
            response = response,
            scenario = scenario,
            resolver = Resolver(),
            requestType = requestPattern,
            responsePattern = responsePattern,
            originalRequest = originalRequest,
            scenarioStub = ScenarioStub(
                data = data,
                stubToken = token,
                response = response,
                request = originalRequest,
            ),
        )
    }

    private fun fakeStatefulMatcher(
        initialCount: Int,
        onMatch: (Int) -> Unit = {},
    ): FakeStatefulMatcher {
        return FakeStatefulMatcher(initialCount, onMatch)
    }

    private class FakeStatefulMatcher(initialCount: Int, onMatch: (Int) -> Unit) {
        private val stateLock = Any()
        private var committed = initialCount
        private var staged = initialCount
        val firstMatchEntered = CountDownLatch(1)
        val stub = mockk<HttpStubData>(relaxed = true)
        val response = HttpResponse(
            status = 200,
            body = StringValue("ok"),
            headers = mapOf("Content-Type" to "text/plain"),
        )

        init {
            every { stub.matchesRequestPattern(any()) } returns Result.Success()
            every { stub.response } returns response
            every { stub.responsePattern } returns HttpResponsePattern(response)
            every { stub.partial } returns null
            every { stub.scenario } returns null
            every { stub.hasCompleteAuthoredSecurityRequirement() } returns false
            every { stub.matches(any()) } answers {
                synchronized(stateLock) {
                    firstMatchEntered.countDown()
                    staged = committed
                    onMatch(committed)
                    if (committed == 0) {
                        Result.Failure("exhausted")
                    } else {
                        staged = committed - 1
                        Result.Success()
                    }
                }
            }

            every { stub.utilize() } answers {
                synchronized(stateLock) {
                    committed = staged
                    false
                }
            }
        }

        fun committedCount(): Int = synchronized(stateLock) { committed }
    }
}
