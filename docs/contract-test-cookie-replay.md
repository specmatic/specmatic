# Replay cookies across contract tests

This spec supersedes the example precedence and session replay scope in [Cookie API keys in OpenAPI contract tests](cookie-api-key-contract-tests.md).

## Problem Statement

Contract tests can send a configured cookie API key, but they cannot reuse cookies returned by earlier test requests or by an Enterprise login fixture. Authors also need to override the session in individual examples to exercise rejected credentials.

## Solution

Each generated contract-test batch shares a thread-safe cookie store. Resolve example cookie values through the existing header substitution flow. Before sending a request, merge eligible live cookies with resolved example pairs, with the example winning by cookie name. For a missing cookie API key, use an eligible live value, the existing configured or environment credential, then the existing generated fallback.

## User Stories

1. As a test author, I want a login response to populate the store so later requests can use the issued session.
2. As an Enterprise test author, I want a before fixture to populate the same store so the current test can authenticate.
3. As a test author using preflight login, I want to supply the negotiated session through existing API key configuration or the security scheme's environment variable.
4. As a test author, I want to omit a security cookie from an example so it can be supplied at runtime.
5. As a test author expecting 401 or 403, I want an explicit example cookie to override a live session.
6. As a test author, I want inline and external examples to resolve their cookie values through the existing substitution flow.
7. As a test author, I want an example's other cookies and eligible live cookies to coexist.
8. As a test author, I want extra live cookies to be accepted even when the operation declares no cookie.
9. As a test author, I want examples to reject undeclared cookies unless the operation declares the raw Cookie header.
10. As a test author, I want the raw Cookie header schema to constrain the example while named cookie security is resolved independently.
11. As a test author, I want fallback generation when all credential sources are empty.
12. As a test operator, I want separate batches to start with fresh stores and concurrent accesses to be thread-safe.

## Implementation Decisions

- Create one internally synchronized store in Feature for each batch of generated ScenarioAsTest instances. Keep existing scheduling. Use URL-aware cookie storage for origin, path, expiry and Secure semantics.
- Record each Set-Cookie from test HTTP responses and Enterprise HTTP before-fixture responses using the URL that received it. Install fixture response cookies before constructing the current test request.
- Apply precedence separately for each cookie name. Resolved example pairs win for their names, then eligible stored cookies, then configured cookie API key values, then generated cookie API key defaults. A Cookie header with other names leaves the security lookup active. Expected status does not change this order.
- Keep ordinary cookie header validation, security alternatives and non-cookie credentials on the existing paths. For authored examples, permit a missing security cookie for runtime resolution. Without a declared Cookie header, accept only declared cookie security names in the example. Live request matching tolerates extra cookies.
- Carry authored cookie values through request preparation without synthesizing an undeclared header parameter. Keep existing header and query API key precedence and mock matching behavior.

## Testing Decisions

- Exercise Feature-generated tests through the existing test execution seam. Verify the outgoing request after a prior response, an explicit invalid example overriding a live session, config and generated fallbacks, overrides by name, and isolation between batches.
- Use the existing Enterprise before-fixture seam with an HTTP login that returns Set-Cookie, then assert that the protected request sends it. Cover omission, fallback and authored override through the highest available execution seam.
- Check cookie eligibility, multiple Set-Cookie fields, declaration validation and preservation of existing contract and mock behavior.

## Out of Scope

- Adding a new test scheduler, dependency ordering, authentication protocol, or preflight command.
- Expanding general OpenAPI cookie parameter support or adding structured Set-Cookie response assertions.
- Changing the credential behavior of header and query API keys.

## Further Notes

The OSS runtime and Enterprise fixture integration are two local implementation tasks. The Enterprise task consumes the OSS fixture response observer. This Markdown file is the implementation brief.
