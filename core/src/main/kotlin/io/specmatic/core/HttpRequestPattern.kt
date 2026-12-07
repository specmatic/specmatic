package io.specmatic.core
import io.ktor.util.*
import io.specmatic.conversions.NoSecurityScheme
import io.specmatic.conversions.OpenAPISecurityScheme
import io.specmatic.conversions.OptionalBodyPattern
import io.specmatic.core.Result.Failure
import io.specmatic.core.Result.Success
import io.specmatic.core.discriminator.DiscriminatorBasedItem
import io.specmatic.core.discriminator.DiscriminatorBasedValueGenerator
import io.specmatic.core.discriminator.DiscriminatorMetadata
import io.specmatic.core.matchers.TemplateResolver
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.pattern.EmptyStringPattern
import io.specmatic.core.pattern.ExactValuePattern
import io.specmatic.core.pattern.HasException
import io.specmatic.core.pattern.HasValue
import io.specmatic.core.pattern.IgnoreUnexpectedKeys
import io.specmatic.core.pattern.Pattern
import io.specmatic.core.pattern.QueryParameterArrayPattern
import io.specmatic.core.pattern.QueryParameterScalarPattern
import io.specmatic.core.pattern.REQUEST_BODY_FIELD
import io.specmatic.core.pattern.ReturnValue
import io.specmatic.core.pattern.Row
import io.specmatic.core.pattern.ValueDetails
import io.specmatic.core.pattern.allOrNothingCombinationIn
import io.specmatic.core.pattern.attempt
import io.specmatic.core.pattern.breadCrumb
import io.specmatic.core.pattern.isDollarMethodOrLookup
import io.specmatic.core.pattern.isOptional
import io.specmatic.core.pattern.isPatternToken
import io.specmatic.core.pattern.isSubstitution
import io.specmatic.core.pattern.newBasedOn
import io.specmatic.core.pattern.newMapBasedOn
import io.specmatic.core.pattern.parsedPattern
import io.specmatic.core.pattern.patternFromValueUsing
import io.specmatic.core.pattern.resolvedHop
import io.specmatic.core.pattern.returnValue
import io.specmatic.core.pattern.returnValues
import io.specmatic.core.pattern.singleLineDescription
import io.specmatic.core.pattern.withoutOptionality
import io.specmatic.core.matchers.MatcherResolutionMode
import io.specmatic.core.substitution.SubstitutionImpl
import io.specmatic.core.utilities.toStringMap
import io.specmatic.core.value.EmptyString
import io.specmatic.core.value.JSONArrayValue
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.StringValue
import io.specmatic.core.value.Value
import io.specmatic.core.value.XMLNode

private const val MULTIPART_FORMDATA_BREADCRUMB = "MULTIPART-FORMDATA"
const val METHOD_BREAD_CRUMB = "METHOD"
private const val FORM_FIELDS_BREADCRUMB = "FORM-FIELDS"
const val CONTENT_TYPE = "Content-Type"
private const val OPTIONAL_CONTENT_TYPE = "Content-Type?"

private fun String.isContentTypeHeaderKey(): Boolean =
    equals(CONTENT_TYPE, ignoreCase = true) || equals(OPTIONAL_CONTENT_TYPE, ignoreCase = true)

val invalidRequestStatuses = listOf(400, 422)

data class HeaderMatchParams(val request: HttpRequest, val headersResolver: Resolver?, val defaultResolver: Resolver, val failures: List<Failure>)

data class HttpRequestPattern(
    val headersPattern: HttpHeadersPattern = HttpHeadersPattern(),
    val httpPathPattern: HttpPathPattern? = null,
    val httpQueryParamPattern: HttpQueryParamPattern = HttpQueryParamPattern(emptyMap()),
    val method: String? = null,
    val body: Pattern = EmptyStringPattern,
    val formFieldsPattern: Map<String, Pattern> = emptyMap(),
    val multiPartFormDataPattern: List<MultiPartFormDataPattern> = emptyList(),
    val securitySchemes: List<OpenAPISecurityScheme> = listOf(NoSecurityScheme()),
    val formFieldPointers: Map<String, String> = emptyMap(),
    val multiPartPointers: Map<String, String> = emptyMap(),
    val undeclaredRequestVariantMetadata: UndeclaredRequestVariantMetadata = UndeclaredRequestVariantMetadata()
) {
    private data class ExactPayloadOverride(
        val contentType: String?,
        val bodyPattern: Pattern
    )

    private val undeclaredRequestVariant: UndeclaredRequestVariant? =
        undeclaredRequestVariantMetadata.toUndeclaredRequestVariant(this)

    fun getHeaderKeys() = headersPattern.headerNames

    fun getQueryParamKeys() = httpQueryParamPattern.queryKeyNames

    fun nestedObjectQueryParamsByName(): Map<String, NestedObjectQueryParam> {
        return httpQueryParamPattern.nestedObjectQueryParamsByName()
    }

    fun matches(incomingHttpRequest: HttpRequest, resolver: Resolver, headersResolver: Resolver? = null, requestBodyReqex: Regex? = null): Result {
        val result = incomingHttpRequest to resolver to
                ::matchPath then
                ::matchMethod then
                ::matchSecurityScheme then
                ::matchQuery then
                { (request, defaultResolver, failures) ->
                    matchHeaders(HeaderMatchParams(request, headersResolver, defaultResolver, failures))
                } then
                ::matchFormFields then
                ::matchMultiPartFormData then
                ::matchBody then
                {
                    (request, resolver, failures) ->
                    if (requestBodyReqex?.matches(request.bodyString) == false)
                        MatchSuccess(Triple(request, resolver, failures.plus(Failure("Request did not match regex $requestBodyReqex"))))
                    else
                        MatchSuccess(Triple(request, resolver, failures))
                } then
                ::summarize otherwise
                ::handleError toResult
                ::returnResult

        return when (result) {
            is Failure -> result.breadCrumb("REQUEST")
            else -> result
        }
    }

    fun matchesPathAndMethod(
        incomingHttpRequest: HttpRequest,
        resolver: Resolver
    ): Result {
        val result = incomingHttpRequest to resolver to
                ::matchPath then
                ::matchMethod then
                ::summarize otherwise
                ::handleError toResult
                ::returnResult

        val matchFailureButSameStructure = (
            incomingHttpRequest.method == method &&
            (result as? Failure)?.hasReason(FailureReason.URLPathParamMismatchButSameStructure) == true
        )

        return when (result) {
            is Failure -> result.failureReason(
                failureReason = if (matchFailureButSameStructure) FailureReason.URLPathParamMismatchButSameStructure else result.failureReason
            ).breadCrumb("REQUEST")
            else -> result
        }
    }

    fun matchesPathStructureMethodAndContentType(incomingHttpRequest: HttpRequest, resolver: Resolver): Result {
        val contentTypeMatches = headersPattern.matchContentType(incomingHttpRequest.headers to resolver)
        if (contentTypeMatches is MatchFailure<*>) {
            return contentTypeMatches.error.breadCrumb(BreadCrumb.REQUEST.plus(BreadCrumb.PARAM_HEADER).value)
        }

        return matchesPathStructureAndMethod(incomingHttpRequest, resolver)
    }

    fun matchesRequestIdentityIgnoringPayload(incomingHttpRequest: HttpRequest, resolver: Resolver): Result {
        val requestWithoutPayload = dropPayloadFromRequest(incomingHttpRequest)
        val patternWithoutPayload = dropPayloadFromRequestPattern()

        return patternWithoutPayload.matches(requestWithoutPayload, resolver, resolver)
    }

    private fun dropPayloadFromRequestPattern(): HttpRequestPattern = copy(
        headersPattern = headersPattern.copy(
            pattern = headersPattern.pattern.filterKeys { !it.isContentTypeHeaderKey() },
            ancestorHeaders = headersPattern.ancestorHeaders?.filterKeys { !it.isContentTypeHeaderKey() },
            contentType = null
        ),
        body = NoBodyPattern,
        formFieldsPattern = emptyMap(),
        multiPartFormDataPattern = emptyList()
    )

    private fun dropPayloadFromRequest(incomingHttpRequest: HttpRequest): HttpRequest = incomingHttpRequest.copy(
        headers = incomingHttpRequest.headers.filterKeys { !it.isContentTypeHeaderKey() },
        body = NoBodyValue,
        formFields = emptyMap(),
        multiPartFormData = emptyList()
    )

    fun matchesPathStructureAndMethod(incomingHttpRequest: HttpRequest, resolver: Resolver): Result {
        val result = matchesPathAndMethod(incomingHttpRequest, resolver)
        return result.takeUnless {
            it is Failure && it.hasReason(FailureReason.URLPathParamMismatchButSameStructure)
        } ?: Success()
    }

    private fun matchSecurityScheme(parameters: Triple<HttpRequest, Resolver, List<Failure>>): MatchingResult<Triple<HttpRequest, Resolver, List<Failure>>> {
        val (httpRequest, resolver, failures) = parameters
        val modifiedHttpRequest = withoutSecuritySchemes(httpRequest)
        val results = securityMatches(httpRequest, resolver)

        SchemePresence.entries.forEach { presence ->
            val presenceResults = results.filter { it.presence == presence }.map { it.result }
            val presencesSuccess = presenceResults.filterIsInstance<Success>()
            val presenceFailures = presenceResults.filterIsInstance<Failure>()

            if (presencesSuccess.isNotEmpty()) {
                return MatchSuccess(Triple(modifiedHttpRequest, resolver, failures.plus(presenceFailures)))
            }

            if (presenceFailures.isNotEmpty()) {
                return MatchSuccess(Triple(modifiedHttpRequest, resolver, failures.plus(presenceFailures)))
            }
        }

        val completeFailure = Result.fromFailures(results.map { it.result }.filterIsInstance<Failure>())
            .withRuleViolation(OpenApiRuleViolation.NO_MATCHING_SECURITY_SCHEME) as? Failure

        return if (completeFailure == null) MatchSuccess(Triple(modifiedHttpRequest, resolver, failures))
        else MatchSuccess(Triple(modifiedHttpRequest, resolver, failures.plus(completeFailure)))
    }

    private fun securityMatches(httpRequest: HttpRequest, resolver: Resolver): List<SecurityMatch> {
        return securitySchemes.map { securityScheme ->
            SecurityMatch(
                scheme = securityScheme,
                result = securityScheme.matches(httpRequest, resolver).breadCrumb(BreadCrumb.PARAMETERS.value),
                presence = when {
                    securityScheme.isInRequest(httpRequest, complete = true) -> SchemePresence.FULL
                    securityScheme.isInRequest(httpRequest, complete = false) -> SchemePresence.PARTIAL
                    else -> SchemePresence.ABSENT
                },
            )
        }
    }

    private fun selectSecurityMatches(results: List<SecurityMatch>): List<SecurityMatch> {
        val selectedPresence = SchemePresence.entries.firstOrNull { presence -> results.any { it.presence == presence } } ?: return emptyList()
        return results.filter { it.presence == selectedPresence }
    }

    fun matchesSignature(other: HttpRequestPattern): Boolean =
        httpPathPattern!!.toInternalPath() == other.httpPathPattern!!.toInternalPath() && method.equals(method)

    private fun matchMultiPartFormData(parameters: Triple<HttpRequest, Resolver, List<Failure>>): MatchingResult<Triple<HttpRequest, Resolver, List<Failure>>> {
        val (httpRequest, resolver, failures) = parameters

        if (multiPartFormDataPattern.isEmpty() && httpRequest.multiPartFormData.isEmpty()) {
            return MatchSuccess(parameters)
        }

        val results: List<Result?> = multiPartFormDataPattern.map { type ->
            val results = httpRequest.multiPartFormData.map { value ->
                type.matches(value, resolver)
            }

            val result = results.find { it is Success } ?: results.find { it is Failure && it.failureReason != FailureReason.PartNameMisMatch }?.breadCrumb(type.name, resolver.locate(multiPartPointers[withoutOptionality(type.name)]))?.breadCrumb(MULTIPART_FORMDATA_BREADCRUMB)
            result ?: when {
                isOptional(type.name) -> Success()
                else -> null
            }
        }

        val payloadFailures: List<Failure> = results.filterIsInstance<Failure>()

        val typeKeys = multiPartFormDataPattern.map { withoutOptionality(it.name) }.sorted()
        val valueKeys = httpRequest.multiPartFormData.map { it.name }.sorted()

        val missingInType: List<Failure> = valueKeys.filter { it !in typeKeys }.map {
            Failure(
                message = resolver.mismatchMessages.unexpectedKey("part", it),
                ruleViolation = StandardRuleViolation.UNKNOWN_PROPERTY
            ).breadCrumb(it).breadCrumb(MULTIPART_FORMDATA_BREADCRUMB)
        }

        val originalTypeKeys = multiPartFormDataPattern.map { it.name }.sorted()
        val missingInValue = originalTypeKeys.filter { !isOptional(it) }.filter { withoutOptionality(it) !in valueKeys }.map { partName ->
            Failure(
                message = resolver.mismatchMessages.expectedKeyWasMissing("part", withoutOptionality(partName)),
                ruleViolation = StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            ).breadCrumb(withoutOptionality(partName), resolver.locate(multiPartPointers[withoutOptionality(partName)])).breadCrumb(MULTIPART_FORMDATA_BREADCRUMB)
        }

        val allFailures: List<Failure> = missingInValue.plus(missingInType).plus(payloadFailures)

        return if(allFailures.isEmpty())
            MatchSuccess(parameters)
        else
            MatchSuccess(Triple(httpRequest, resolver, failures.plus(allFailures)))
    }

    fun matchFormFields(parameters: Triple<HttpRequest, Resolver, List<Failure>>): MatchingResult<Triple<HttpRequest, Resolver, List<Failure>>> {
        val (httpRequest, resolver, _: List<Failure>) = parameters

        val keyErrorResults: List<Failure> = resolver.findKeyErrorList(formFieldsPattern, httpRequest.formFields).map {
            it.toMatchFailure("form field", resolver.mismatchMessages)
                .breadCrumb(it.name, resolver.locate(formFieldPointers[withoutOptionality(it.name)]))
                .breadCrumb(FORM_FIELDS_BREADCRUMB)
        }

        val payloadResults: List<Result> = formFieldsPattern
            .filterKeys { key -> withoutOptionality(key) in httpRequest.formFields }
            .map { (key, pattern) ->
                val fieldName = withoutOptionality(key)
                Triple(fieldName, pattern, httpRequest.formFields.getValue(fieldName))
            }
            .map { (key, pattern, value) ->
                Triple(
                    key,
                    runCatching { pattern.parse(value, resolver) }.getOrDefault(StringValue(value)),
                    pattern
                )
            }
            .map { (key, value, pattern) ->
                when (val result = resolver.matchesPattern(pattern, value)) {
                    is Failure -> result.breadCrumb(key, resolver.locate(formFieldPointers[withoutOptionality(key)])).breadCrumb(FORM_FIELDS_BREADCRUMB)
                    else -> result
                }
            }

        val allFailures = keyErrorResults.plus(payloadResults.filterIsInstance<Failure>())

        return if(allFailures.isEmpty())
            MatchSuccess(parameters)
        else
            MatchSuccess(Triple(httpRequest, resolver, allFailures))
    }

    private fun matchHeaders(parameters: HeaderMatchParams): MatchingResult<Triple<HttpRequest, Resolver, List<Failure>>> {
        val (httpRequest, headersResolver, defaultResolver, failures) = parameters
        val headers = when {
            !declaresCookieHeader() -> httpRequest.headers.minusCaseInsensitive(COOKIE_HEADER)
            httpRequest.metadata.cookieHeaderBeforeReplay != null ->
                httpRequest.headers.minusCaseInsensitive(COOKIE_HEADER) + httpRequest.metadata.cookieHeaderBeforeReplay
            else -> httpRequest.headers
        }
        return when (val result = this.headersPattern.matches(headers, headersResolver ?: defaultResolver)) {
            is Failure -> {
                val failureReason = result.traverseFailureReason()
                val breadCrumbResult = result.breadCrumb(BreadCrumb.PARAMETERS.value)
                if (failureReason == FailureReason.ContentTypeMismatch)
                    MatchFailure(breadCrumbResult)
                else
                    MatchSuccess(Triple(httpRequest, defaultResolver, failures.plus(breadCrumbResult)))
            }
            else -> MatchSuccess(Triple(httpRequest, defaultResolver, failures))
        }
    }

    private fun matchBody(parameters: Triple<HttpRequest, Resolver, List<Failure>>): MatchingResult<Triple<HttpRequest, Resolver, List<Failure>>> {
        val (httpRequest, resolver, failures) = parameters

        val result = try {
            // TODO: Review Body String Logic
            val bodyValue =
                if (httpRequest.body is JSONObjectValue || httpRequest.body is JSONArrayValue || httpRequest.body is XMLNode) {
                    httpRequest.body
                } else if (isPatternToken(httpRequest.bodyString) ||
                    isDollarMethodOrLookup(httpRequest.bodyString) ||
                    isSubstitution(httpRequest.bodyString)
                ) {
                    StringValue(httpRequest.bodyString)
                } else {
                    body.parse(httpRequest.bodyString, resolver)
                }

            resolver.matchesPattern(body, bodyValue).breadCrumb("BODY")
        } catch (e: ContractException) {
            e.failure().breadCrumb("BODY")
        }

        return when (result) {
            is Failure -> MatchSuccess(Triple(httpRequest, resolver, failures.plus(result)))
            else -> MatchSuccess(parameters)
        }
    }

    private fun matchMethod(parameters: Triple<HttpRequest, Resolver, List<Failure>>): MatchingResult<Triple<HttpRequest, Resolver, List<Failure>>> {
        val (httpRequest, resolver, failures) = parameters

        method.let {
            return if (!it.equals(httpRequest.method, ignoreCase = true))
                MatchFailure(
                    mismatchFailure(
                        expected = method.orEmpty(),
                        actual = httpRequest.method.orEmpty(),
                        mismatchMessages = resolver.mismatchMessages,
                        ruleViolation = OpenApiRuleViolation.METHOD_MISMATCH
                    ).withFailureReason(FailureReason.MethodMismatch).breadCrumb(METHOD_BREAD_CRUMB)
                )
            else
                MatchSuccess(Triple(httpRequest, resolver, failures))
        }
    }

    private fun matchPath(parameters: Pair<HttpRequest, Resolver>): MatchingResult<Triple<HttpRequest, Resolver, List<Failure>>> {
        val (httpRequest, resolver) = parameters
        val result = matchesPath(httpRequest.path!!, resolver)
        return if (result is Failure) {
            if (result.failureReason == FailureReason.URLPathMisMatch)
                MatchFailure(result)
            else
                MatchSuccess(Triple(parameters.first, parameters.second, listOf(result)))
        }
        else
            MatchSuccess(Triple(parameters.first, parameters.second, emptyList()))
    }

    fun matchesPath(
        path: String,
        resolver: Resolver
    ) = httpPathPattern!!.matches(path, resolver)

    private fun matchQuery(parameters: Triple<HttpRequest, Resolver, List<Failure>>): MatchingResult<Triple<HttpRequest, Resolver, List<Failure>>> {
        val (httpRequest, resolver, failures) = parameters

        val updatedResolver =
            if (httpQueryParamPattern.extensibleQueryParams)
                resolver.copy(findKeyErrorCheck = resolver.findKeyErrorCheck.withUnexpectedKeyCheck(IgnoreUnexpectedKeys))
            else
                resolver

        val result = httpQueryParamPattern.matches(httpRequest, updatedResolver)

        return if (result is Failure)
            MatchSuccess(Triple(httpRequest, resolver, failures.plus(result)))
        else
            MatchSuccess(parameters)
    }

    fun generateExactHttpRequestPatternFrom(request: HttpRequest, resolver: Resolver): HttpRequestPattern =
        generateExactHttpRequestPatternFrom(request, resolver, exactPayloadOverride = null)

    fun generateExactHttpRequestPatternUsingWrongContentType(request: HttpRequest, resolver: Resolver): HttpRequestPattern =
        generateExactHttpRequestPatternFrom(
            request,
            resolver,
            exactPayloadOverride = ExactPayloadOverride(
                contentType = request.contentType(),
                bodyPattern = request.body.exactMatchElseType()
            )
        )

    fun generateExactHttpRequestPatternUsingWrongMethod(request: HttpRequest, resolver: Resolver): HttpRequestPattern =
        useContractMethodForReporting(generateExactHttpRequestPatternFrom(request, resolver))

    internal fun withUndeclaredRequestVariantFor(
        responseStatus: Int,
        metadata: UndeclaredRequestVariantMetadata
    ): HttpRequestPattern =
        copy(undeclaredRequestVariantMetadata = metadata.forResponseStatus(responseStatus))

    internal fun hasUndeclaredRequestVariant(): Boolean =
        undeclaredRequestVariant != null

    internal fun isUndeclaredMethodVariant(): Boolean =
        undeclaredRequestVariant as? UndeclaredMethod405Variant != null

    internal fun requestMatchesPathAndMethodForExpectedStatus(
        requestedResponseStatus: Int?,
        request: HttpRequest,
        resolver: Resolver
    ): Boolean =
        requestBelongsToUndeclaredVariantFor(requestedResponseStatus, request, resolver)
            ?: matchesPathStructureAndMethod(request, resolver).isSuccess()

    internal fun requestMatchesIdentityForResponseStatus(
        responseStatus: Int,
        request: HttpRequest,
        resolver: Resolver
    ): Boolean =
        requestBelongsToUndeclaredVariantFor(responseStatus, request, resolver)
            ?: matchesPathStructureMethodAndContentType(request, resolver).isSuccess()

    internal fun matchesUndeclaredRequestFor(
        responseStatus: Int,
        request: HttpRequest,
        resolver: Resolver
    ): Result? =
        undeclaredRequestVariantFor(responseStatus)?.matchesUndeclaredRequest(request, resolver)

    internal fun matchesExampleRequest(request: HttpRequest, resolver: Resolver): Result =
        undeclaredRequestVariant?.matchesUndeclaredRequest(request, resolver)
            ?: matches(request, resolver, resolver)

    internal fun checkExampleCookieNames(header: String?): Result {
        if (header == null || declaresCookieHeader()) return Success()
        val names = securitySchemes.flatMap { it.cookieSecurityNames }.toSet()
        val unexpected = header.split(';').map(String::trim).filter(String::isNotEmpty)
            .filterNot { it.cookieName() in names }
        return Result.fromFailures(unexpected.map { pair ->
            val name = pair.cookieName()
            Failure(
                breadCrumb = "REQUEST.PARAMETERS.HEADER.$COOKIE_HEADER",
                message = if (name == null) {
                    "Cookie entry '$pair' must use the name=value format."
                } else {
                    "Cookie '$name' in this example must be declared by a cookie security scheme used by this operation. " +
                        "Remove '$name' from the example or declare a Cookie header parameter on the operation."
                },
            )
        })
    }

    internal fun matchesDeclaredCookieHeader(headers: Map<String, String>, resolver: Resolver): Boolean {
        val cookie = headersPattern.pattern.getCaseInsensitiveCheckOptional(COOKIE_HEADER) ?: return true
        return HttpHeadersPattern(pattern = mapOf(cookie.toPair())).matches(headers, resolver).isSuccess()
    }

    private fun declaresCookieHeader(): Boolean =
        headersPattern.pattern.getCaseInsensitiveCheckOptional(COOKIE_HEADER) != null

    internal fun exampleRequestBelongsToPattern(
        request: HttpRequest,
        resolver: Resolver
    ): Boolean =
        undeclaredRequestVariant?.exampleRequestBelongsToPattern(request, resolver)
            ?: matchesPathStructureMethodAndContentType(request, resolver).isSuccess()

    internal fun externalRequestExampleForUndeclaredGeneration(requestExample: HttpRequest?): HttpRequest? =
        undeclaredRequestVariant?.requestExampleToUseInsteadOfGenerating(requestExample)

    internal fun applyUndeclaredVariantToGeneratedRequest(request: HttpRequest, requestExample: HttpRequest?): HttpRequest =
        undeclaredRequestVariant?.applyToGeneratedRequest(request, requestExample) ?: request

    internal fun exactRequestPatternForUndeclaredRequest(
        request: HttpRequest,
        resolver: Resolver
    ): UndeclaredRequestPatternResult? =
        undeclaredRequestVariant?.exactRequestPatternFor(request, resolver)

    internal fun generateExactRequestPatternForStub(
        request: HttpRequest,
        resolver: Resolver
    ): HttpRequestPattern =
        undeclaredRequestVariant?.stubRequestPatternFor(request, resolver)
            ?: generateExactHttpRequestPatternFrom(request, resolver)

    internal fun disallowedMethodFor405Example(): String? =
        (undeclaredRequestVariant as? UndeclaredMethod405Variant)?.disallowedMethodForExample()

    internal fun unsupportedContentTypeFor415Example(): String? =
        (undeclaredRequestVariant as? UndeclaredMediaType415Variant)?.unsupportedContentTypeForExample()

    internal fun requestWithUnsupportedContentTypeFor415Example(request: HttpRequest): HttpRequest? =
        (undeclaredRequestVariant as? UndeclaredMediaType415Variant)?.requestWithUnsupportedContentTypeForExample(
            request
        )

    internal fun requestWithValidUnsupportedContentTypeFor415Example(request: HttpRequest): HttpRequest? =
        (undeclaredRequestVariant as? UndeclaredMediaType415Variant)?.requestWithValidUnsupportedContentTypeForExample(
            request
        )

    private fun requestBelongsToUndeclaredVariantFor(
        requestedResponseStatus: Int?,
        request: HttpRequest,
        resolver: Resolver
    ): Boolean? =
        undeclaredRequestVariantFor(requestedResponseStatus)?.requestBelongsToPattern(request, resolver)

    private fun undeclaredRequestVariantFor(responseStatus: Int?): UndeclaredRequestVariant? =
        undeclaredRequestVariant?.takeIf { it.responseStatus == responseStatus }

    private fun useContractMethodForReporting(requestPattern: HttpRequestPattern): HttpRequestPattern =
        requestPattern.copy(method = method)

    private fun generateExactHttpRequestPatternFrom(
        request: HttpRequest,
        resolver: Resolver,
        exactPayloadOverride: ExactPayloadOverride?
    ): HttpRequestPattern {
        var requestPattern = HttpRequestPattern(undeclaredRequestVariantMetadata = undeclaredRequestVariantMetadata)
        val parseValueToType: (Value) -> Pattern = { it.exactMatchElseType() }
        val authoredRequest = request.withoutSpecmaticGeneratedSecurityParameters()

        return attempt(breadCrumb = "REQUEST") {
            if (method == null) {
                throw missingParam("HTTP method")
            }
            if (httpPathPattern == null) {
                throw missingParam("URL path")
            }

            requestPattern = requestPattern.copy(method = request.method)

            requestPattern = attempt(breadCrumb = "URL") {
                val path = request.path ?: ""
                val pathTypes = this.httpPathPattern.patternFrom(path, resolver, parseValueToType).allParameters()
                val queryParamTypes = toExactTypeMapForQueryParameters(authoredRequest.queryParams, httpQueryParamPattern, resolver)
                requestPattern.copy(
                    httpPathPattern = HttpPathPattern(pathTypes, path),
                    httpQueryParamPattern = HttpQueryParamPattern(
                        queryParamTypes,
                        additionalProperties = httpQueryParamPattern.additionalProperties,
                        extensibleQueryParams = httpQueryParamPattern.extensibleQueryParams,
                        formExplodedObjectQueryParams = httpQueryParamPattern.formExplodedObjectQueryParams,
                        parameterPointers = httpQueryParamPattern.parameterPointers,
                        collisionGroupsByWireKey = httpQueryParamPattern.collisionGroupsByWireKey
                    )
                )
            }

            requestPattern = attempt(breadCrumb = BreadCrumb.PARAM_HEADER.value) {
                val headersWithRelevantFields = headersPattern.removeContentType(authoredRequest.headers)

                val headersFromRequest = toExactTypeMap(
                    toLowerCaseKeys(headersWithRelevantFields),
                    toLowerCaseKeys(headersPattern.pattern),
                    resolver,
                )

                val exactHeadersPattern = headersPattern.copy(
                    pattern = headersFromRequest,
                    ancestorHeaders = headersFromRequest.mergeIgnoringCaseAndOptionalsWith(headersPattern.pattern),
                )

                requestPattern.copy(
                    headersPattern = exactPayloadOverride?.let { exactHeadersPattern.copy(contentType = it.contentType) }
                        ?: exactHeadersPattern
                )
            }

            requestPattern = attempt(breadCrumb = "BODY") {
                requestPattern.copy(
                    body = exactPayloadOverride?.bodyPattern ?: when (request.body) {
                        EmptyString -> EmptyStringPattern
                        NoBodyValue -> NoBodyPattern
                        is StringValue -> exactEncompassedType(request.bodyString, null, body, resolver)
                        else -> this.body.patternFrom(request.body, resolver, parseValueToType)
                    }
                )
            }

            requestPattern = attempt(breadCrumb = "FORM FIELDS") {
                requestPattern.copy(formFieldsPattern = toExactTypeMap(request.formFields, formFieldsPattern, resolver))
            }

            val multiPartFormDataRequestMap =
                request.multiPartFormData.fold(emptyMap<String, MultiPartFormDataValue>()) { acc, part ->
                    acc.plus(part.name to part)
                }

            attempt(breadCrumb = "MULTIPART DATA") {
                requestPattern.copy(multiPartFormDataPattern = multiPartFormDataPattern.filter {
                    withoutOptionality(it.name) in multiPartFormDataRequestMap
                }.map {
                    val key = withoutOptionality(it.name)
                    it.withExample(multiPartFormDataRequestMap.getValue(key))
                })
            }
        }
    }

    private fun <ValueType> toLowerCaseKeys(map: Map<String, ValueType>) =
        map.map { (key, value) -> key.toLowerCasePreservingASCIIRules() to value }.toMap()

    private fun toExactTypeMap(
        values: Map<String, String>,
        types: Map<String, Pattern>,
        resolver: Resolver
    ): Map<String, Pattern> {
        val withoutOptionality = types.mapKeys { withoutOptionality(it.key) }
        return values.mapValues { (key, value) ->
            withoutOptionality[key]?.let { type ->
                attempt(breadCrumb = key) { exactEncompassedType(value, key, type, resolver) }
            } ?: parsedPattern(value)
        }
    }

    private fun toExactTypeMapForQueryParameters(
        queryParams: QueryParameters,
        httpQueryParamPattern: HttpQueryParamPattern,
        resolver: Resolver
    ): Map<String, Pattern> {
        val patterns: Map<String, Pattern> = httpQueryParamPattern.queryPatterns

        val paramsWithinPattern = patterns.filterKeys { withoutOptionality(it) in queryParams.paramPairs.map { it.first } }.map {
            val key = withoutOptionality(it.key)
            val pattern = it.value

            attempt(breadCrumb = key) {
                val values: List<String> = queryParams.getValues(key)
                when (pattern) {
                    is QueryParameterArrayPattern -> {
                        val queryParameterValuePatterns = values.map { value ->
                            exactEncompassedType(value, key, pattern.pattern.first(), resolver)
                        }
                        key to QueryParameterArrayPattern(queryParameterValuePatterns, key)
                    }

                    is QueryParameterScalarPattern -> {
                        key to QueryParameterScalarPattern(
                            exactEncompassedType(
                                values.single(),
                                key,
                                pattern.pattern,
                                resolver
                            )
                        )
                    }

                    else -> {
                        throw ContractException("Non query type: $pattern found")
                    }
                }
            }
        }.toMap()

        val paramsUnaccountedFor = queryParams.paramPairs.filter { (name, _) ->
            name !in paramsWithinPattern
        }.groupBy { (name, _) ->
            name
        }

        if (httpQueryParamPattern.additionalProperties == null) {
            val paramsOutsidePattern = unaccountedQueryParamsToMap(paramsUnaccountedFor)
            return paramsWithinPattern + paramsOutsidePattern
        }

        val additionalPropertiesResult = paramsUnaccountedFor.map { (_, values) ->
            values.map { (_, rawValue) ->
                val value = httpQueryParamPattern.additionalProperties.parse(rawValue, resolver)
                httpQueryParamPattern.additionalProperties.matches(value, resolver)
            }
        }.flatten()

        val matchResult = Result.fromResults(additionalPropertiesResult)
        if (matchResult is Failure)
            throw ContractException(matchResult.toFailureReport())

        val paramsOutsidePattern = unaccountedQueryParamsToMap(paramsUnaccountedFor)
        return paramsWithinPattern + paramsOutsidePattern
    }

    private fun unaccountedQueryParamsToMap(paramsUnaccountedFor: Map<String, List<Pair<String, String>>>) =
        paramsUnaccountedFor.map { (name, values) ->
            val pattern = if (values.size > 1) {
                QueryParameterArrayPattern(values.map { ExactValuePattern(StringValue(it.second)) }, name)
            } else {
                QueryParameterScalarPattern(ExactValuePattern(StringValue(values.single().second)))
            }

            name to pattern
        }.toMap()

    private fun exactEncompassedType(valueString: String, key: String?, type: Pattern, resolver: Resolver): Pattern {
        return when {
            isPatternToken(valueString) -> resolvedHop(parsedPattern(valueString, key), resolver)
            isDollarMethodOrLookup(valueString) ->
                patternFromValueUsing(type, StringValue(valueString), resolver) { it.exactMatchElseType() }
            else -> runCatching { type.parseToType(valueString, resolver) }.getOrElse { StringValue(valueString).exactMatchElseType() }
        }
    }

    fun generate(resolver: Resolver): HttpRequest {
        return attempt(breadCrumb = "REQUEST") {
            if (method == null) {
                throw missingParam("HTTP method")
            }
            HttpRequest()
                .updateMethod(method)
                .generateAndUpdateURL(resolver)
                .generateAndUpdateBody(resolver, body)
                .generateAndUpdateHeaders(resolver)
                .generateAndUpdateFormFieldsValues(resolver)
                .generateAndUpdateSecuritySchemes(resolver)
                .generateAndUpdateMultiPartData(resolver)
        }
    }

    fun generateV2(resolver: Resolver): List<DiscriminatorBasedItem<HttpRequest>> {
        return attempt(breadCrumb = "REQUEST") {
            val baseRequest = generate(resolver)

            DiscriminatorBasedValueGenerator.generateDiscriminatorBasedValues(
                resolver,
                body
            ).map {
                DiscriminatorBasedItem(
                    discriminator = DiscriminatorMetadata(
                        discriminatorProperty = it.discriminatorProperty,
                        discriminatorValue = it.discriminatorValue,
                    ),
                    value = baseRequest.updateBody(it.value)
                )
            }
        }
    }

    private fun HttpRequest.generateAndUpdatePath(resolver: Resolver): HttpRequest {
        if (httpPathPattern == null) {
            throw missingParam("URL path")
        }
        return this.updatePath(httpPathPattern.generate(resolver))
    }

    private fun HttpRequest.generateAndUpdateQueryParam(resolver: Resolver): HttpRequest {
        val queryParams = httpQueryParamPattern.generate(resolver)
        return queryParams.fold(this) { request, queryParam ->
            request.updateQueryParam(queryParam.first, queryParam.second)
        }
    }

    private fun HttpRequest.generateAndUpdateURL(resolver: Resolver): HttpRequest {
        return attempt(breadCrumb = "URL") {
            this.generateAndUpdatePath(resolver)
                .generateAndUpdateQueryParam(resolver)
        }
    }

    private fun HttpRequest.generateAndUpdateBody(resolver: Resolver, body: Pattern): HttpRequest {
        return attempt(breadCrumb = "BODY") {
            resolver.withCyclePrevention(body) {cyclePreventedResolver ->
                val generatedValue = body.generate(cyclePreventedResolver)
                this.updateBody(generatedValue)
            }
        }
    }

    private fun HttpRequest.generateAndUpdateHeaders(resolver: Resolver): HttpRequest {
        return attempt(breadCrumb = BreadCrumb.PARAMETERS.value) {
            this.copy(
                headers = headersPattern.generate(
                    resolver.updateLookupPath(BreadCrumb.PARAMETERS.value)
                )
            )
        }
    }

    private fun HttpRequest.generateAndUpdateFormFieldsValues(resolver: Resolver): HttpRequest {
        val formFieldsValue = attempt(breadCrumb = "FORM FIELDS") {
            formFieldsPattern.map { (key, pattern) ->
                val fieldName = withoutOptionality(key)
                fieldName to attempt(breadCrumb = fieldName) {
                    resolver.withCyclePrevention(pattern) { cyclePreventedResolver ->
                        cyclePreventedResolver.generate(pattern)
                    }.toString()
                }
            }.toMap()
        }
        if(formFieldsValue.isEmpty()) return this
        return this.copy(
            formFields = formFieldsValue,
            headers = this.headers.plus(CONTENT_TYPE to "application/x-www-form-urlencoded")
        )
    }

    private fun HttpRequest.generateAndUpdateSecuritySchemes(resolver: Resolver): HttpRequest {
        val secured = securitySchemes.fold(this) { request, securityScheme ->
            securityScheme.addTo(request, resolver.updateLookupPath(BreadCrumb.PARAMETERS.value))
        }
        if (!declaresCookieHeader() || secured.metadata.securityCookieNames.isEmpty()) return secured

        val originalCookieHeader = cookieHeaders()
        return secured.copy(metadata = secured.metadata.copy(cookieHeaderBeforeReplay = originalCookieHeader))
    }

    private fun HttpRequest.generateAndUpdateMultiPartData(resolver: Resolver): HttpRequest {
        val multipartData = attempt(breadCrumb = "MULTIPART DATA") {
            multiPartFormDataPattern.mapIndexed { index, multiPartFormDataPattern ->
                attempt(breadCrumb = "[$index]") { multiPartFormDataPattern.generate(resolver) }
            }
        }
        if(multipartData.isEmpty()) return this
        return this.copy(
            multiPartFormData = multipartData,
            headers = this.headers.plus(CONTENT_TYPE to "multipart/form-data")
        )
    }

    fun newBasedOn(row: Row, initialResolver: Resolver, status: Int = 0): Sequence<ReturnValue<HttpRequestPattern>> {
        val allowInvalidRequest = status in 400..499
        val resolver = if (allowInvalidRequest) initialResolver.invalidRequestResolver() else initialResolver

        return returnValue(breadCrumb = "REQUEST") {
            val newHttpPathPatterns: Sequence<ReturnValue<HttpPathPattern?>> = returnValue(breadCrumb = BreadCrumb.PARAM_PATH.value) {
                httpPathPattern?.let { httpPathPattern ->
                    val newURLPathSegmentPatternsList = if (status.toString().startsWith("2")) {
                        httpPathPattern.newBasedOn(row, resolver)
                    } else httpPathPattern.readFrom(row, resolver)
                    newURLPathSegmentPatternsList.map { HttpPathPattern(it, httpPathPattern.toInternalPath()) }.map { HasValue(it) }
                } ?: sequenceOf(HasValue(null))
            }

            val newQueryParamsPatterns: Sequence<ReturnValue<HttpQueryParamPattern>> = returnValue(breadCrumb = BreadCrumb.PARAM_QUERY.value) {
                if (status.toString().startsWith("2")) {
                    httpQueryParamPattern.addComplimentaryPatterns(
                        httpQueryParamPattern.newBasedOn(row, resolver),
                        row,
                        resolver
                    )
                } else {
                    httpQueryParamPattern.readFrom(
                        row,
                        resolver,
                        shouldGenerateMandatoryEntryIfMissing(resolver, status)
                    )
                }
            }

            val newHeadersPattern: Sequence<ReturnValue<HttpHeadersPattern>> = returnValue(breadCrumb = BreadCrumb.PARAM_HEADER.value) {
                if (status.toString().startsWith("2")) {
                    headersPattern.addComplimentaryPatterns(
                        headersPattern.newBasedOn(row, resolver),
                        row,
                        resolver,
                        BreadCrumb.PARAM_HEADER.value
                    )
                } else {
                    headersPattern.readFrom(
                        row,
                        resolver,
                        shouldGenerateMandatoryEntryIfMissing(resolver, status),
                        BreadCrumb.PARAM_HEADER.value
                    )
                }
            }

            val newBodies: Sequence<ReturnValue<Pattern>> = returnValue(breadCrumb = "BODY") BODY@ {
                val rawRequestBody = row.getFieldOrNull(REQUEST_BODY_FIELD) ?: return@BODY resolver.generateHttpRequestBodies(this.body, row)
                val parsedValue = runCatching {
                    if (isSubstitution(rawRequestBody)) return@runCatching StringValue(rawRequestBody)
                    val parsedValue = body.parse(rawRequestBody, resolver)
                    if (!allowInvalidRequest) resolver.matchesPattern(body, parsedValue).throwOnFailure()
                    parsedValue
                }.getOrElse { e ->
                    if (allowInvalidRequest) StringValue(rawRequestBody)
                    else throw e
                }

                val requestBodyAsIs = ExactValuePattern(parsedValue)
                if (status in 200..299)
                    resolver.generateHttpRequestBodies(this.body, row, requestBodyAsIs)
                else
                    sequenceOf(HasValue(requestBodyAsIs))
            }

            val newFormFieldsPatterns: Sequence<ReturnValue<Map<String, Pattern>>> = returnValue(breadCrumb = "FORM-FIELDS") {
                if (status.toString().startsWith("2")) {
                    allOrNothingCombinationIn(formFieldsPattern, resolver.resolveRow(row)) { selectedFields ->
                        newMapBasedOn(selectedFields, row, resolver)
                    }.map { result ->
                        result.ifValue { fields -> fields.mapKeys { (key, _) -> withoutOptionality(key) } }
                    }
                } else {
                    readFrom(
                        formFieldsPattern,
                        row,
                        resolver,
                        shouldGenerateMandatoryEntryIfMissing(resolver, status)
                    ).map { HasValue(it) }
                }
            }
            val newFormDataPartLists: Sequence<ReturnValue<List<MultiPartFormDataPattern>>> = returnValue(breadCrumb = "FORM-DATA") {
                newMultiPartBasedOn(multiPartFormDataPattern, row, resolver).map { HasValue(it) }
            }

            newHttpPathPatterns.flatMap { newPathParamPatternValue ->
                val pathParamPattern = newPathParamPatternValue.value
                newQueryParamsPatterns.flatMap { newQueryParamPatternValue ->
                    val queryParamPattern = newQueryParamPatternValue.value
                    newBodies.flatMap { newBodyPatternValue ->
                        val bodyPattern = newBodyPatternValue.value
                        newHeadersPattern.flatMap { newHeadersPatternValue ->
                            val headersPattern = newHeadersPatternValue.value
                            newFormFieldsPatterns.flatMap { newFormFieldsPatternValue ->
                                val formFieldsPattern = newFormFieldsPatternValue.value
                                newFormDataPartLists.flatMap { newFormDataPartListValue ->
                                    val formDataPartList = newFormDataPartListValue.value
                                    val newRequestPattern = HttpRequestPattern(
                                        headersPattern = headersPattern,
                                        httpPathPattern = pathParamPattern,
                                        httpQueryParamPattern = queryParamPattern,
                                        method = method,
                                        body = bodyPattern,
                                        formFieldsPattern = formFieldsPattern,
                                        multiPartFormDataPattern = formDataPartList,
                                        undeclaredRequestVariantMetadata = undeclaredRequestVariantMetadata
                                    )

                                    val schemeInRow = securitySchemes.find { it.isInRow(row) }

                                    if (schemeInRow != null) {
                                        sequenceOf(schemeInRow.addTo(newRequestPattern, row))
                                    } else {
                                        securitySchemes.asSequence().map {
                                            newRequestPattern.copy(securitySchemes = listOf(it))
                                        }
                                    }.map { requestPattern ->
                                        val requestValueDetails = listOf(
                                            newHeadersPatternValue,
                                            newBodyPatternValue,
                                            newQueryParamPatternValue
                                        ).filterIsInstance<HasValue<*>>().flatMap { it.valueDetails }
                                        HasValue(requestPattern, requestValueDetails)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun <T, U> Sequence<T>.flatMap(fn: (T) -> Sequence<ReturnValue<U>>): Sequence<ReturnValue<U>> {
        val iterator = this.iterator()

        return sequence {
            try {
                while(iterator.hasNext()) {
                    val next = iterator.next()

                    val results: Sequence<ReturnValue<U>> = fn(next)

                    yieldAll(results)
                }
            } catch(t: Throwable) {
                yield(HasException(t))
            }
        }
    }

    private fun shouldGenerateMandatoryEntryIfMissing(resolver: Resolver, status: Int): Boolean {
        if(resolver.isNegative) return true
        val isNon4xxResponseStatus = status.toString().startsWith("4").not()
        return isNon4xxResponseStatus
    }

    private fun shouldGenerateNoBodyNegativeScenario(): Boolean {
        return body !is OptionalBodyPattern && body !is NoBodyPattern && headersPattern.contentType?.lowercase() != "text/plain"
    }

    fun newBasedOn(resolver: Resolver): Sequence<HttpRequestPattern> {
        return attempt(breadCrumb = "REQUEST") {
            val newHttpPathPatterns = httpPathPattern?.let { httpPathPattern ->
                val newURLPathSegmentPatternsList = httpPathPattern.newBasedOn(resolver)
                newURLPathSegmentPatternsList.map { HttpPathPattern(it, httpPathPattern.toInternalPath()) }
            } ?: sequenceOf<HttpPathPattern?>(null)

            val newQueryParamsPatterns = httpQueryParamPattern.newBasedOn(resolver)
            val newBodies = attempt(breadCrumb = "BODY") {
                resolver.withCyclePrevention(body) { cyclePreventedResolver ->
                    body.newBasedOn(cyclePreventedResolver)
                }
            }
            val newHeadersPattern = headersPattern.newBasedOn(resolver)
            val newFormFieldsPatterns = allOrNothingCombinationIn(
                formFieldsPattern,
                Row(),
                null,
                null,
                returnValues { selectedFields: Map<String, Pattern> -> newBasedOn(selectedFields, resolver) }
            ).map { result ->
                result.value.mapKeys { (key, _) -> withoutOptionality(key) }
            }
            //TODO: Backward Compatibility
            val newFormDataPartLists = newMultiPartBasedOn(multiPartFormDataPattern, Row(), resolver)

            newHttpPathPatterns.flatMap { newPathParamPattern ->
                newQueryParamsPatterns.flatMap { newQueryParamPattern ->
                    newBodies.flatMap { newBody ->
                        newHeadersPattern.flatMap { newHeadersPattern ->
                            newFormFieldsPatterns.flatMap { newFormFieldsPattern ->
                                newFormDataPartLists.flatMap { newFormDataPartList ->
                                    val newRequestPattern = HttpRequestPattern(
                                        headersPattern = newHeadersPattern,
                                        httpPathPattern = newPathParamPattern,
                                        httpQueryParamPattern = newQueryParamPattern,
                                        method = method,
                                        body = newBody,
                                        formFieldsPattern = newFormFieldsPattern,
                                        multiPartFormDataPattern = newFormDataPartList,
                                        undeclaredRequestVariantMetadata = undeclaredRequestVariantMetadata
                                    )

                                    securitySchemes.map {
                                        newRequestPattern.copy(securitySchemes = listOf(it))
                                    }.asSequence().map { HasValue(it) }
                                }
                            }
                        }
                    }
                }
            }.map { it.value }
        }
    }

    fun testDescription(): String {
        return "$method ${httpPathPattern.toString()}"
    }

    fun negativeBasedOn(row: Row, resolver: Resolver): Sequence<ReturnValue<HttpRequestPattern>> {
        return returnValue(breadCrumb = "REQUEST") {
            val newHttpPathPatterns: Sequence<ReturnValue<HttpPathPattern>?> =
                httpPathPattern?.let { httpPathPattern ->
                    httpPathPattern.negativeBasedOn(row, resolver)
                        .map { it.ifValue { HttpPathPattern(it, httpPathPattern.toInternalPath()) } }
                } ?: sequenceOf(null)

            val newQueryParamsPatterns = httpQueryParamPattern.negativeBasedOn(row, resolver)

            val newBodies: Sequence<ReturnValue<out Pattern>> = (returnValue(breadCrumb = "BODY") returnNewBodies@ {
                val rawRequestBody = row.getFieldOrNull(REQUEST_BODY_FIELD) ?: return@returnNewBodies body.negativeBasedOn(row, resolver)
                if (isSubstitution(rawRequestBody)) return@returnNewBodies body.negativeBasedOn(row, resolver)
                val parsedValue = body.parse(rawRequestBody, resolver)
                body.matches(parsedValue, resolver).throwOnFailure()
                this.body.negativeBasedOn(row.noteRequestBody(), resolver)
            }).let { generatedBodyNegatives ->
                if (shouldGenerateNoBodyNegativeScenario()) {
                    sequenceOf(HasValue(NoBodyPattern, "has been omitted", "BODY")).plus(generatedBodyNegatives)
                } else {
                    generatedBodyNegatives
                }
            }

            val newHeadersPattern = headersPattern.negativeBasedOn(row, resolver, BreadCrumb.PARAM_HEADER.value)
            val newFormFieldsPatterns = newMapBasedOn(formFieldsPattern, row, resolver).map { it.value }
            val newFormDataPartLists = newMultiPartBasedOn(multiPartFormDataPattern, row, resolver)

            val securitySchemeInRow = securitySchemes.find { scheme -> scheme.isInRow(row) }
            sequence {
                try {
                    // If security schemes are present, for now we'll just take the first scheme and assign it to each negative request pattern.
                    // Ideally we should generate negative patterns from the security schemes and use them.
                    val positivePattern: HttpRequestPattern = newBasedOn(row, resolver, 400).first().value
                    newHttpPathPatterns.forEach { pathParamPatternR ->
                        if (pathParamPatternR != null) {
                            yield(pathParamPatternR.ifValue { pathParamPattern ->
                                positivePattern.copy(httpPathPattern = pathParamPattern)
                            })
                        }
                    }
                    newQueryParamsPatterns.forEach { queryParamPatternR ->
                        yield(
                            queryParamPatternR.ifValue { queryParamPattern ->
                                positivePattern.copy(httpQueryParamPattern = queryParamPattern)
                            }
                        )
                    }
                    newBodies.forEach { newBodyPatternR ->
                        yield(
                            newBodyPatternR.ifValue { newBodyPattern -> positivePattern.copy(body = newBodyPattern) }
                        )
                    }
                    newHeadersPattern.forEach { newHeaderPatternR ->
                        yield(
                            newHeaderPatternR.ifValue { newHeaderPattern ->
                                positivePattern.copy(headersPattern = newHeaderPattern)
                            }
                        )
                    }
                    newFormFieldsPatterns.forEach { newFormFieldPattern ->
                        yield(
                            HasValue(positivePattern.copy(formFieldsPattern = newFormFieldPattern))
                        )
                    }
                    newFormDataPartLists.forEach { newFormDataPartListPattern ->
                        yield(
                            HasValue(positivePattern.copy(multiPartFormDataPattern = newFormDataPartListPattern))
                        )
                    }
                } catch (t: Throwable) {
                    yield(HasException(t))
                }
            }.withSecuritySchemeElseFirst(row, securitySchemeInRow)
        }
    }

    private fun Sequence<ReturnValue<HttpRequestPattern>>.withSecuritySchemeElseFirst(row: Row, scheme: OpenAPISecurityScheme?): Sequence<ReturnValue<HttpRequestPattern>> {
        return this.map {
            it.ifValue { requestPattern ->
                scheme?.addTo(requestPattern, row) ?: requestPattern.copy(securitySchemes = listOf(securitySchemes.first()))
            }
        }
    }

    private fun hasCookieSecurity(): Boolean = securitySchemes.any { it.includesCookieSecurity }

    fun addPathParamsToRows(requestPath: String, row: Row, resolver: Resolver): Row {
        return httpPathPattern?.let { httpPathPattern ->
            val pathParams = httpPathPattern.extractPathParams(requestPath, resolver).toStringMap()
            return row.addFields(pathParams)
        } ?: row
    }

    fun getSubstitution(
        runningRequest: HttpRequest,
        originalRequest: HttpRequest,
        data: JSONObjectValue,
        resolver: Resolver,
        strictMode: Boolean,
    ): Substitution {
        return SubstitutionImpl.from(
            data = data,
            resolver = resolver,
            strictMode = strictMode,
            runningRequest = runningRequest,
            originalRequest = originalRequest,
        )
    }

    fun withoutOptionality(request: HttpRequest, resolver: Resolver): HttpRequest {
        return request.copy(
            body = body.eliminateOptionalKey(request.body, resolver)
        )
    }

    fun fixRequest(request: HttpRequest, resolver: Resolver): HttpRequest {
        val sanitizedRequest = withoutSecuritySchemes(request)
        val fixedRequest = sanitizedRequest.copy(
            method = method,
            body = body.fixValue(sanitizedRequest.body, resolver),
            path = httpPathPattern?.fixValue(sanitizedRequest.path, resolver),
            queryParams = httpQueryParamPattern.fixValue(sanitizedRequest.queryParams, resolver),
            headers = headersPattern.fixValue(sanitizedRequest.headers, resolver.disableOverrideUnexpectedKeyCheck().updateLookupPath(BreadCrumb.PARAMETERS.value)),
        )

        return fixSecuritySchemes(request, fixedRequest, resolver)
    }

    private fun fixSecuritySchemes(originalRequest: HttpRequest, request: HttpRequest, resolver: Resolver): HttpRequest {
        val selectedMatches = selectSecurityMatches(securityMatches(originalRequest, resolver))
        if (selectedMatches.isEmpty()) return request

        return selectedMatches.fold(request) { fixedRequest, securityMatch ->
            val fixedSecurityRequest = securityMatch.scheme.fixValue(originalRequest, resolver)
            securityMatch.scheme.copyFromTo(fixedSecurityRequest, fixedRequest)
        }
    }

    fun resolveTemplates(
        resolver: Resolver,
        request: HttpRequest,
        data: JSONObjectValue = JSONObjectValue(),
        resolutionMode: MatcherResolutionMode = MatcherResolutionMode.RUNTIME,
    ): ReturnValue<HttpRequest> {
        val engine = TemplateResolver.create(resolutionMode)
            ?: return HasValue(request)

        val path = httpPathPattern?.resolveTemplates(
            data = data,
            engine = engine,
            resolver = resolver,
            path = request.path,
        )?.breadCrumb(BreadCrumb.PARAM_PATH.value) ?: HasValue(null)

        val queryParams = httpQueryParamPattern.resolveTemplates(
            data = data,
            engine = engine,
            resolver = resolver,
            queryParams = request.queryParams,
        ).breadCrumb(BreadCrumb.PARAM_QUERY.value)

        val headers = headersPattern.resolveTemplates(
            data = data,
            engine = engine,
            headers = request.headers,
            resolver = resolver.updateLookupPath(BreadCrumb.PARAMETERS.value),
        ).breadCrumb(BreadCrumb.PARAM_HEADER.value)

        val body = engine.resolve(
            data = data,
            pattern = body,
            resolver = resolver,
            value = request.body,
        ).breadCrumb("BODY")

        return HasValue(request)
            .combine(path) { req, it -> req.copy(path = it) }
            .combine(queryParams) { req, it -> req.copy(queryParams = it) }
            .combine(headers) { req, it -> req.copy(headers = it) }
            .combine(body) { req, it -> req.copy(body = it) }
            .breadCrumb("REQUEST")
    }

    fun fillInTheBlanks(request: HttpRequest, resolver: Resolver): HttpRequest {
        val sanitizedRequest = withoutSecuritySchemes(request)
        val path = httpPathPattern?.fillInTheBlanks(
            path = sanitizedRequest.path, resolver = resolver
        )?.breadCrumb(BreadCrumb.PARAM_PATH.value) ?: HasValue(null)

        val queryParams = httpQueryParamPattern.fillInTheBlanks(
            queryParams = sanitizedRequest.queryParams, resolver = resolver
        ).breadCrumb(BreadCrumb.PARAM_QUERY.value)

        val headers = headersPattern.fillInTheBlanks(
            headers = sanitizedRequest.headers, resolver = resolver.updateLookupPath(BreadCrumb.PARAMETERS.value)
        ).breadCrumb(BreadCrumb.PARAM_HEADER.value)

        val body = body.fillInTheBlanks(sanitizedRequest.body, resolver).breadCrumb("BODY")

        return HasValue(request)
            .combine(path) { req, it -> req.copy(path = it) }
            .combine(queryParams) { req, it -> req.copy(queryParams = it) }
            .combine(headers) { req, it -> req.copy(headers = it) }
            .combine(body) { req, it -> req.copy(body = it) }
            .ifValue { copySecuritySchemes(request, it) }
            .breadCrumb("REQUEST")
            .value
    }

    private fun copySecuritySchemes(originalRequest: HttpRequest, request: HttpRequest): HttpRequest {
        return securitySchemes.fold(request) { req, securityScheme ->
            securityScheme.copyFromTo(originalRequest, req)
        }
    }

    private fun withoutSecuritySchemes(request: HttpRequest): HttpRequest {
        val sanitized = securitySchemes.fold(request) { req, securityScheme ->
            securityScheme.removeParam(req)
        }

        val declaredCookieHeader = headersPattern.pattern.getCaseInsensitiveCheckOptional(COOKIE_HEADER)
        val originalCookie = request.headers.getCaseInsensitive(COOKIE_HEADER)
        if (declaredCookieHeader == null || originalCookie == null || !hasCookieSecurity()) return sanitized
        return sanitized.copy(headers = sanitized.headers.minusCaseInsensitive(COOKIE_HEADER) + originalCookie.toPair())
    }

    fun resolveSubstitutions(substitution: Substitution, request: HttpRequest, resolver: Resolver): ReturnValue<HttpRequest> {
        val path = httpPathPattern?.resolveSubstitutions(
            path = request.path, resolver = resolver, substitution = substitution
        )?.breadCrumb(BreadCrumb.PARAM_PATH.value) ?: HasValue(null)

        val queryParams = httpQueryParamPattern.resolveSubstitutions(
            queryParams = request.queryParams, resolver = resolver, substitution = substitution
        ).breadCrumb(BreadCrumb.PARAM_QUERY.value)

        val headersResolver = resolver.updateLookupPath(BreadCrumb.PARAMETERS.value)
        val headers = headersPattern.resolveSubstitutions(
            headers = request.headers, resolver = headersResolver, substitution = substitution
        ).breadCrumb(BreadCrumb.PARAM_HEADER.value)

        val body = body.resolveSubstitutions(substitution, request.body, resolver).breadCrumb("BODY")
        return HasValue(request)
            .combine(path) { req, it -> req.copy(path = it) }
            .combine(queryParams) { req, it -> req.copy(queryParams = it) }
            .combine(headers) { req, it -> req.copy(headers = it) }
            .combine(body) { req, it -> req.copy(body = it) }
            .breadCrumb("REQUEST")
    }

    fun getSOAPAction(): String? {
        return when(val soapActionPattern = headersPattern.getSOAPActionPattern()) {
            is ExactValuePattern -> soapActionPattern.pattern.toStringLiteral()
            else -> null
        }
    }
}

private enum class SchemePresence { FULL, PARTIAL, ABSENT }
private data class SecurityMatch(val scheme: OpenAPISecurityScheme, val presence: SchemePresence, val result: Result)

fun missingParam(missingValue: String): ContractException {
    return ContractException("$missingValue is missing. Can't generate the contract test.")
}

fun newMultiPartBasedOn(
    partList: List<MultiPartFormDataPattern>,
    row: Row,
    resolver: Resolver
): Sequence<List<MultiPartFormDataPattern>> {
    val values = partList.map { part ->
        attempt(breadCrumb = part.name) {
            part.newBasedOn(row, resolver)
        }
    }

    return multiPartListCombinations(values)
}

fun multiPartListCombinations(values: List<Sequence<MultiPartFormDataPattern?>>): Sequence<List<MultiPartFormDataPattern>> {
    if (values.isEmpty())
        return sequenceOf(emptyList())

    val value: Sequence<MultiPartFormDataPattern?> = values.last()
    val subLists = multiPartListCombinations(values.dropLast(1))

    return subLists.flatMap { list ->
        value.map { type ->
            when (type) {
                null -> list
                else -> list.plus(type)
            }
        }
    }
}

private fun Map<String, Pattern>.mergeIgnoringCaseAndOptionalsWith(other: Map<String, Pattern>): Map<String, Pattern> {
    val thisNormalizedKeys = this.keys.map(::withoutOptionality).map(String::toLowerCasePreservingASCIIRules).toSet()
    return buildMap {
        putAll(this@mergeIgnoringCaseAndOptionalsWith)
        putAll(other.filterKeys { withoutOptionality(it).toLowerCasePreservingASCIIRules() !in thisNormalizedKeys })
    }
}

fun <T> patternWithKeyCombinationDetailsFrom(
    patternMapValue: ReturnValue<Map<String, Pattern>>,
    keyId: String,
    buildPattern: (Map<String, Pattern>) -> T,
): ReturnValue<T> {
    return patternMapValue.ifHasValue {
        val existingValueDescription = it.valueDetails.singleLineDescription()
        val patternMap = it.value
        val keys = patternMap.keys.map { key ->
            withoutOptionality(key)
        }.joinToString(", ") { key -> "'$key'" }

        val keyCombinationMessage = when {
            patternMap.isEmpty() -> ""
            patternMap.size == 1 -> "contains the $keyId $keys"
            else -> "contains the ${keyId}s $keys"
        }

        val message =
            when {
                existingValueDescription.isBlank() -> keyCombinationMessage
                else -> "$keyCombinationMessage AND $existingValueDescription"
            }

        HasValue(
            buildPattern(patternMap),
            listOf(ValueDetails(messages = listOf(message)))
        )
    }
}
