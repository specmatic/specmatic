# Support cookie API keys in OpenAPI contract tests

## Problem Statement

Specmatic contract tests support OpenAPI API keys in headers and query parameters. Users whose APIs read a credential from a cookie cannot use the same configuration and test generation flow with an OpenAPI cookie security scheme. Moving an API key from a header into a cookie should preserve the contract-test behavior users already rely on.

## Solution

Support OpenAPI security schemes declared as `type: apiKey` and `in: cookie` in HTTP contract tests. Look up the credential by security scheme name using existing API key configuration. Use the scheme's `name` as the cookie name on the request. Follow header API key precedence for inline and external examples, and compose with existing operation security requirements.

## User Stories

1. As an API developer, I want to declare cookie authentication in OpenAPI, so that Specmatic can exercise the same security requirement clients use.
2. As a contract test author, I want to configure the cookie credential by security scheme name, so that my existing API key configuration works when an API moves the credential into a cookie.
3. As a contract test author, I want generated requests to include the named auth cookie, so that the service can authenticate the request.
4. As a test author using inline OpenAPI examples, I want the configured credential to replace an example auth cookie, so that my tests follow the header API key behavior I already use.
5. As a test author using external JSON examples, I want a supplied auth cookie to take precedence when the example fully supplies the security requirement, so that I can test a specific session value with a default credential configured.
6. As a test author checking an expired session, I want an external example to send the expired value and assert the documented 401 response, so that I can verify the service rejects it.
7. As a test author omitting the auth cookie from an example, I want the configured credential filled in, so that I can reuse the example across environments.
8. As a test author without a configured credential, I want the current generated-string fallback, so that request generation can still produce the expected request shape.
9. As a test author with other request cookies, I want them retained and the auth cookie emitted once, so that credential injection preserves the rest of the request.
10. As a test author whose operation requires multiple schemes together, I want the required credentials sent together, so that I can exercise the documented security requirement.
11. As a test author with a partially specified combined requirement, I want the existing composite behavior, so that changing an API key's location does not alter how the requirement is filled.
12. As a test author whose operation allows alternative schemes, I want cookie auth to take part in existing alternative selection, so that generated requests follow the OpenAPI security declaration.
13. As a test author exercising an operation with an empty security override, I want the runner to skip cookie credential injection, so that the test can exercise the public operation.
14. As a test author running generated negative tests, I want authentication to accompany a request mutated elsewhere, so that an early authentication failure does not hide the behavior under test.
15. As a test operator, I want cookie auth to follow existing API key logging and reporting behavior, so that request diagnostics remain familiar.

## Implementation Decisions

- Extend the OpenAPI security scheme conversion and HTTP contract-test request construction to support API keys located in cookies. Reuse the API key credential lookup and existing generated-string fallback. No new configuration fields are required.
- Inject or copy the credential by cookie name. Preserve unrelated cookie pairs and emit a single pair for the auth cookie being applied. Track generated credentials at the named-cookie level wherever the contract-test pipeline needs to distinguish supplied values from generated ones.
- Follow header API key precedence through each example source. Inline OpenAPI example construction applies the configured credential or generated fallback to the auth cookie, even when the inline example supplies a value. External JSON example execution preserves a supplied auth cookie when the example fully represents the applicable security requirement. An omitted credential uses configuration or the generated fallback.
- Use existing security requirement handling for combined schemes, alternatives, inheritance, and operation overrides. A partially specified combined requirement follows existing composite injection behavior, which can replace a supplied component when filling the whole requirement.
- An expected 401 only determines the response assertion. For example, an external example specifying an expired session can exercise rejection when it supplies the complete security requirement. Explicit 4xx tests continue to preserve supplied invalid request values through the existing contract-test path.
- Generated negative tests retain the existing security selection behavior while mutating the request field under test. Cookie auth uses existing request logging and reporting behavior.
- The shared OpenAPI loader and security matcher also recognize cookie API keys for mocks. When an inline mock example has a generated auth cookie, match its other cookie pairs without requiring that generated value, consistent with generated header API keys.

## Testing Decisions

- Exercise the OpenAPI HTTP contract-test entry point and capture the request at the existing test executor boundary. Assert the outbound cookie pairs and the test result, including expected response status. Prefer this seam over tests of cookie parsing helpers or direct calls to security scheme internals.
- Cover configured credentials and the generated fallback, inline replacement, external preservation, omitted credentials in explicit 401 examples, and preservation of unrelated cookies with a single emitted auth pair.
- Cover complete and partial combined requirements, authentication alternatives, an empty operation security override, and a generated negative test for a non-auth field. Verify the partial combined case against existing header behavior.
- Use existing HTTP contract-test integration coverage for API key authentication and the existing scenario execution tests as prior art. Check affected conformance expectations as part of implementation.

## Out of Scope

- Capturing or replaying session cookies across requests.
- Ordinary OpenAPI cookie parameters and structured assertions on Set-Cookie response attributes.
- Changes to query API key precedence or the introduction of a cross-scheme way to explicitly omit configured credentials.
- Changes to Studio or logging and redaction policy.

## Further Notes

The precedence rules were traced in the existing contract-test source. An end-to-end regression check should confirm them at the request boundary. The existing ADR on preserving invalid requests in explicit 4xx contract tests applies to the contract-test path.
