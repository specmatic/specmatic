# Changelog

All notable customer-facing changes are documented here.

Each release section should stand on its own and describe the behavior shipped in this repo.

## Release Notes Instructions

1. Inspect the release window with `git log`, `git diff --stat`, and PR metadata from `gh pr view`.
2. Summarize only customer-facing runtime behavior, CLI behavior, contract semantics, reporting behavior, or tooling that ships from this repo.
3. Do not call out noise such as workflow edits, `ci skip`, raw version bumps, dependency churn, or minor refactors unless they materially change product behavior.
4. Keep each section standalone. Do not tell readers to look in another repo for the real notes.
5. Before drafting the section, compare the bundled dependency versions in the current `gradle.properties` against the last release tag's `gradle.properties` and identify every bundled repo version that changed.
6. For each changed bundled repo version, inspect that repo's changelog or release notes for the exact version delta being shipped, then fold only the customer-facing effect into this section.
7. If a bundled repo version changed but its release notes explicitly say there were no user-facing changes, do not add a bullet for it.
8. When this repo rolls in bundled reporting or licensing changes, describe the shipped effect here instead of pointing to another changelog.

## Dependency Fold Instructions

- Required check for this repo before writing the top release section:
  - Compare `specmaticReporterVersion` in `gradle.properties` at `HEAD` vs the previous release tag.
  - If that version changed, read the shipped `specmatic-reporter` release notes for the intervening version(s) and fold those customer-facing effects into this changelog.
  - Then check which `specmatic-license` and `specmatic-html-reporter` version(s) were newly pulled in by that reporter version, and fold their customer-facing effects too.
  - If any bundled repo explicitly reports no user-facing changes for the shipped version, omit it rather than adding dependency-noise bullets.
- When generating notes for this repo, fold in customer-facing changes from:
  - `specmatic-reporter`, bumped in `specmatic/gradle.properties` via `specmaticReporterVersion`
- Because `specmatic-reporter` itself folds in:
  - `specmatic-license`, bumped in `specmatic-reporter/gradle.properties` via `specmaticLicenseVersion`
  - `specmatic-html-reporter`, copied into `specmatic-reporter/specmatic-reporter/src/main/resources/templates/ctrf-report/`
- When generating notes for downstream repos, this repo is consumed by:
  - `enterprise`, bumped in `enterprise/gradle.properties` via `specmaticVersion`

## Unreleased

## 2.58.2

### Added

- OpenAPI discriminator parsing now reports `OAS0045` (error in strict mode, warning in lenient mode) when discriminator declarations conflict across `allOf`, `oneOf`, or `anyOf` schemas, when a mapped schema is missing the discriminator property, or when a mapped discriminator value violates the property's schema.

### Changed

- OpenAPI conversion, example validation, and backward compatibility checks use consistent specification diagnostics: warnings are reported without stopping execution, while specifications containing errors are rejected. Diagnostic handling can be customized through a service-loaded `SpecificationDiagnosticHandler`.
- The CLI `test`, `stub`, and `examples validate` commands no longer expose the `--lenient` option.

### Fixed

- Explicit `discriminator.mapping` declarations on `allOf`, `oneOf`, and `anyOf` schemas are no longer overridden by an implicit discriminator (without `mapping`) on a base schema.
- `oneOf` and `anyOf` schemas now keep all discriminator aliases that map to the same schema (for example, both `CAT` and `TIGER` mapping to `Cat`), and preserve matching discriminator values when generating or fixing `anyOf` payloads.
- Applying explicit discriminator mappings now keeps the property's existing constraints (such as `enum`), only generating examples for allowed values and rejecting values outside those constraints.
- Recursive schemas with discriminators now keep all discriminator alternatives during pattern resolution.

## 2.58.1 (2026-12-17)

### Added

- The MCP server advertises resource support and notifies server-aware tool providers when it is ready, allowing providers to register resources with the running server.

### Fixed

- Contract tests for WSDL services with `schemaResiliencyTests: all` no longer stop with `Premature end of file` after the positive tests. For WSDL operations, `all` now behaves like `positiveOnly`: a WSDL cannot declare the 4xx response a negative test is verified against, so negative SOAP tests are not generated.
- WSDL mocks whose specification path is configured as a relative path (for example `./contracts/service.wsdl`) now start on the base URL configured for them instead of falling back to the default port 9000.

### Security

- Updated bundled Apache SSHD dependencies and corrected Netty and Jackson dependency selection to address vulnerabilities in Git-over-SSH, HTTP/TLS, and JSON handling dependencies.

## 2.58.0 (2026-12-02)

### Added

- HTTP recording proxies support independent TLS configuration for the incoming listener and upstream client certificates, including mutual TLS and client certificate configuration in V2 and V3 configuration files.
- WSDL contracts enforce string and numeric enumerations, including inherited restrictions. Numeric enumerations use type-specific numeric equality, preserve declared spellings in generated SOAP XML, generate test variants for allowed values, and check allowed-value inclusion during backward-compatibility checks.
- WSDL simple types support inline restrictions and unions, with member validation applied to both XML text and CDATA.
- WSDL string restrictions enforce exact lengths, preserve regex delimiters, and preserve tabs and line breaks when escaping generated XML values.

### Fixed

- Backward compatibility checks no longer list or check ordinary YAML/JSON files and schema fragments as standalone OpenAPI specifications. Shared fragments still trigger checks of affected specifications, including through transitive references.

## 2.57.0 (2026-11-25)

### Added

- MCP auto tests support stdio transports.
- WSDL contracts support additional SOAP headers in examples and matching, including headers scoped by namespace and optional header presence.
- WSDL parsing and validation support `xs:anyType`, named unions and lists, and XML Schema date values.
- OpenAPI object schemas enforce `minProperties` and `maxProperties` during parsing, generation, matching, and backward-compatibility checks, with clearer diagnostics for impossible bounds.
- HTTP mocks now support executing `after` fixtures defined in external examples, once the response has been served using the matching example.
- Introduced `supportingInterface` in Specmatic configuration, allowing contracts to participate in contract tests without being tested independently, enabling use cases such as side event-flow verification.

### Changed

- Backward-compatibility checks use parsed V3 configuration to determine which OpenAPI specifications are eligible, avoiding standalone checks of config-defined or otherwise ineligible specifications.
- HTTP mocks decode gzip request bodies before parsing and schema matching, including JSON, URL-encoded forms, and multipart forms.
- Specmatic uses shared reporter parsing APIs for JSON, YAML, and OpenAPI inputs, applying the reporter's common input size limit of 25 Mi code points.
- Insights reports include the reporter's latest customer-facing updates: mock fixture results in CTRF reports, shared parsing APIs for specification metadata, Insights publishing readiness, typed server and client metadata, and Arazzo recognition.

### Fixed

- WSDL/SOAP matching now honors scoped header presence and reports more useful XML diagnostics while validating empty union values and preserving known `xs:all` member errors.
- OpenAPI backward-compatibility discovery avoids treating regular YAML/JSON files and schema fragments as specifications while still checking specifications affected by shared fragments, including transitive references.

## 2.56.1 (2026-11-11)

### Added

- Reporting APIs can generate specification metadata directly from OpenAPI, AsyncAPI, GraphQL, and Protobuf content, returning per-specification parsing errors alongside successful entries.

- Reporting APIs expose Insights publishing readiness and distinguish typed server metadata from client metadata.

### Fixed

- HTTP mocks decode gzip request bodies before parsing and schema matching, including JSON, URL-encoded forms, and multipart forms.

- Contract tests preserve intentionally invalid requests in explicit 4xx examples, including incompatible Accept headers, through request construction and default interceptor validation. Example-derived negative tests are no longer skipped solely for incompatible Accept headers.

- Regex-generated examples use readable characters for `.`, `\S`, `\D`, `\W`, and `\s`, including repeated occurrences and generated prefixes or suffixes. Matching and explicit character-class choices retain their existing semantics. Lookaround expressions retain their existing generation behavior.

- WSDL loading retains messages, port types and bindings from imported documents sharing a target namespace. Shared and circular local imports are loaded once, and conflicting declarations report both source files.

- WSDL element references to complex payloads load when their prefix is declared only in the referring schema. Qualification uses the referenced declaration's source schema while preserving its namespace bindings and occurrence rules.

- OpenAPI 3.1 overlays remain applied when resolving references back to the root document; overlay paths are logged for troubleshooting.

- Backward-compatibility checks accept JSON specifications with a UTF-8 byte-order mark (BOM).

### Security

- Updated the bundled GraphQL parser to remove a vulnerable shaded Guava dependency.

## 2.56.0 (2026-11-06)

### Added

- WSDL/SOAP namespace validation, example matching, generation and compatibility checks, including qualified attributes and SOAP 1.2. Accepts equivalent prefixes and rejects missing or incorrect namespaces. Includes namespace error codes `R1004` and `R1005`.

- WSDL contracts preserve and enforce `minOccurs` and `maxOccurs` for elements, wildcards, sequences, choices, and XSD 1.0 `all` groups, including named group references and zero occurrences. Invalid bounds fail during loading with source context. Generated SOAP cases include occurrence boundaries, and compatibility checks retain numeric ranges and group structure.

- Regex constraints now support lookaheads, lookbehinds, named captures, and lazy quantifiers when generating matching values.

- SARIF lint reports can be submitted to Insights as `linter` reports, including arrays of SARIF reports.

- V3 configuration supports Arazzo run options and richer security-scheme details, including JWT and OAuth settings.

- Insights report publishing accepts an optional idempotency key so retries can be recognized as the same submission.

### Changed

- OpenAPI response matching now uses response media types to select compatible response candidates. `oneOf` generation respects variant-specific required fields, and property-bound constraints remain intact when deriving schemas.

- External example matcher references are resolved before mock responses are filled, so referenced values are applied consistently to served responses.

- Reporter metadata discovery skips `.specmatic` directories, including nested directories, so their contents are not reported as API specifications.

- Raw report submissions to Insights are gzip-compressed.

- Insights HTTP clients transparently decompress gzip and deflate responses, and utilization uploads are gzip-compressed.

### Fixed

- Insights report publishing treats all successful HTTP status codes as successful submissions.

- WSDL loading follows local XSD includes, including nested, repeated and cyclic references and namespace-free schemas adopting their includer’s namespace. Invalid includes report their source and cause.

- WSDL loading retains declarations from multiple XSD documents sharing a target namespace, preserves their source schema context, and reports conflicting declarations with source locations.

- WSDL payload elements with inline `simpleType` restrictions now load correctly, using existing supported constraints when generating and validating SOAP requests and responses.

- `STATUS` filter equality no longer treats generated negative tests as matching every declared 4xx code on the operation. Exact codes such as `STATUS='429'` select only tests with that expected status, so rate-limit example tests can run without schema-resiliency negatives. Use `STATUS='4xx'` (and other `Nxx` class tokens) to select by status class: `4xx` matches generated negatives and declared 4xx tests when those responses remain in scope after the first filter pass.

### Security

- Updated bundled Guava to address security vulnerabilities.

## 2.55.3 (2026-10-05)

## 2.55.2 (2026-10-03)

### Changed

- Partial transient mock examples now match only the fields they specify and return the example response once. A request that does not match those fields no longer consumes the example or receives HTTP status 0.

## 2.55.1 (2026-09-29)

### Changed

- Fixed generated strings for regexes using standalone `\s` and `\S` so vertical tab is treated as whitespace and ECMAScript whitespace is fully excluded from `\S`.
- URL-encoded form requests now honor the OpenAPI schema's `required` list, so examples and requests may omit optional form fields. Generated contract tests cover both all-fields and minimal-fields requests.
- RFC 3339 date-time validation now requires a complete timestamp with a timezone offset and rejects invalid calendar dates, times, and offsets while accepting valid RFC 3339 forms.

## 2.55.0 (2026-09-24)

### Added

- Added the `specmatic config validate` command for validating configuration files, and performing protocol-aware semantic checks. The command supports text or JSON diagnostics, source locations, and validation-specific exit codes for CLI and CI use.
- CTRF test results can now identify connections terminated by a mock before an HTTP response was sent; HTML reports display these results with a `Terminated` badge.

### Changed

- Fixed positive and negative mutation generation for OpenAPI `oneOf` schemas so example rows are routed only to the matching discriminator or schema variant.
- Fixed concurrent transient OpenAPI example handling so each request gets the correct example response, and failed response construction does not consume the transient example.
- Pending report submissions now participate in the shared shutdown lifecycle and are given time to finish before termination.

## 2.54.1 (2026-09-07)

### Changed

- Fixed `send-report` command failing to start when `--metadata` was supplied.
- Fixed OpenAPI and JSON Schema `pattern` matching to use search semantics, so unanchored expressions can match substrings while explicit `^` and `$` anchors continue to constrain the corresponding boundary.
- Fixed generated values for anchored patterns with alternatives and length constraints, including empty alternatives and partial anchors, so generated values remain valid for the original pattern. Unsupported regex structures will use the lenient fallback.
- Insights reporting commands now accept `--run-attempt` and include it with raw report submissions, allowing reports from repeated executions of one CI run to be distinguished.
- CI report publishing now accepts repository and build identifiers supplied through `SPECMATIC_REPO_ID`, `SPECMATIC_BUILD_ID`, `-Dspecmatic.repo.id`, and `-Dspecmatic.build.id`, in addition to command-line options.
- Insights build, repository, branch, and run-attempt details can now be inferred from GitHub Actions, GitLab CI, Azure Pipelines, Jenkins, CircleCI, Bitbucket Pipelines, Buildkite, and TeamCity. `SPECMATIC_*` environment variables and `-Dspecmatic.*` system properties override CI-derived values.

## 2.54.0 (2026-09-03)

### Added

- Added support for column level filtering in the HTML report.
- Added a `validate_examples` MCP tool for validating inline and external OpenAPI examples against their specification, with structured validation results and guidance when Docker paths prevent local validation.

### Changed

- Fixed request fixing to preserve security scheme headers and query parameters and repair invalid security values.
- Fixed regular expressions containing an unescaped `.` so matching and generated values use the same behavior and do not unexpectedly include line terminators.
- License, telemetry, and utilization requests now support HTTP(S) proxies configured through JVM proxy properties or standard proxy environment variables, with NO_PROXY bypass support.
- Use `mock`, `test`, or `backward-compatibility-check` with `--ci` and the Insights repository/build metadata options to submit reports directly to Specmatic Insights. The separate `send-report` follow-up step is deprecated.
- Improved GraphQL specification parsing for large schemas and clearer validation errors for missing or empty query roots and improved parser diagnostics for invalid OpenAPI, AsyncAPI, and gRPC specifications during report generation.
- Improved OpenAPI handling of `default` responses to ensure they only match undeclared statuses. Fixed issues with loading, validating and fixing default response examples. Now, the declared status of a default response example is asserted during contract tests and returned by mocks.
- Renamed the central contract repository report to the Spec Metadata Report. The `spec-metadata-report` command and `spec_metadata_report.json` output are now the primary names, while the previous command name remains an alias and `send-report` continues to consume the previous report filename.

## 2.53.1 (2026-08-22)

### Added

- Added support for column level filters in the HTML report

### Changed

- Fixed the Docker image to expose the `specmatic` executable.
- Updated backward-compatibility hook results to distinguish passed, failed, and reason-specific unknown outcomes, so downstream checks can report why consumer impact could not be determined.


## 2.53.0 (2026-08-14)
### Added

- Added support for loading OpenAPI `multipart/form-data` request examples, including multipart content and external file references for mock.

### Changed

- Fixed loading of OpenAPI examples referenced through internal or external references, with consistent handling of scalar, structured, array, null, and Specmatic values.
- Fixed OpenAPI `multipart/form-data` and `application/x-www-form-urlencoded` examples so their requests use multipart parts or form fields instead of a generic request body, allowing inline and external examples to match request patterns during test generation and mocking.
- Fixed multipart mock request parsing to preserve each part's `Content-Encoding`, so multipart examples declaring an encoding can match the incoming request.
- Fixed request examples for operations with an empty response body so path parameter examples are retained when a request body is present.
- Fixed backward-compatibility change tracking for path parameters defined through `$ref`, preventing unchanged OpenAPI operations from being reported as changed.
- Backward-compatibility checks now report newly added specifications as compatible when no corresponding specification exists on the base branch, and explain the verdict using the base branch name.
- Synchronized the bundled multipart-form-data example schemas with the supported example structure.

## 2.52.0 (2026-08-10)

### Added

- Added support for OpenAPI `openIdConnect` security schemes as bearer-token authentication.

### Changed

- Contract tests now retry documented and undocumented `429 Too Many Requests` responses. Retry delays honor `Retry-After` values expressed as seconds or HTTP dates while retaining compatibility with ISO-8601 timestamps, and every request and response attempt remains available to reporting integrations such as Studio.
- Improved multipart handling across contract tests and mocks. Specification-derived multipart parts no longer assume a filename, example-supplied filenames remain enforceable, and each part's declared content type and encoding are validated consistently.
- Nullable OpenAPI JSON response bodies now accept the literal JSON value `null`, while `null` in scalar parameters and non-JSON payloads remains a string value.
- Strict-mode OpenAPI loading now supports response examples for operations that have no request parameters or request body in the spec. Specmatic uses the first named example from the first `2xx` response and reports clearer warnings for examples it cannot select.
- Coverage reports now retain the OpenAPI `default` response designation when it matches an undeclared response status, so the owning operation is reported as covered.
- Updated the MCP backward compatibility tool to handle Docker-based executions. When required files are unavailable inside the container, the tool returns a complete Docker backward compatibility command to run.
- The bundled CTRF report API now requires `timestamp` and `generatedBy` when constructing reports and exposes `reportId` as a UUID.

## 2.51.1 (2026-07-31)

### Changed

- Fixed OpenAPI `allOf` conversion so a main-schema property overrides a matching member property without generating both optional and required keys.
- Fixed multi-spec stubs to route requests to the most specific matching base-URL path.

## 2.51.0 (2026-07-25)

## Added

- Added load-time validation for `before` and `after` fixtures in external examples, with fuzzy matching for clearer errors.

### Changed

- Fixed: Multipart schema being used to generate filename
- Improved backward compatibility check logs for changed externalised examples.
- Fixed the backward compatibility check file count to exclude externalised examples that are not checked directly.

## 2.50.1 (2026-07-17)

### Added

- Added per-spec run options for Swagger/OpenAPI, actuator, and Swagger UI.

### Changed

- Ability to mock exact values of security parameters using the example requests
- Added MCP mock fixes for spec-file path resolution and gRPC/GraphQL `specmatic.yaml` serialization.

## 2.50.0 (2026-07-06)

### Added

- Added support the following WSDL features
  - substitution groups
  - polymorphic type extension matching
  - abstract types and elements
- WSDL parser performance was improved. Loading of complicated WSDLs should now be much snappier
- Fixes to handle SOAPAction header case insensitively in mock, and fixes to other edge cases

## 2.49.1 (2026-06-30)

### Changed

- Response assertions in contract tests should not run for negative tests

## 2.49.0 (2026-06-29)

### Added

- Added example preprocessor hooks so loaded examples can be transformed before validation and can attach derived data to the active stub scenario when needed.
- Added support for interpolated substitution expressions, allowing values to be filled in and extracted from substrings.
- WSDL parser optimisations
- Improvements to xsi:type handling (WSDL/SOAP)

### Changed

- Fixed a regression in negative test generation so undeclared `4xx` response variants such as `405 Method Not Allowed` and `415 Unsupported Media Type` continue to be exercised instead of being filtered out.
- Improved URL handling across Postman import, proxy routing, remote spec loading, and web-source caching so mixed-case schemes, authorities with underscores, preserved user-info, and explicit ports behave more reliably.
- Improved config-driven target resolution so Specmatic preserves scheme, host, port, path-prefix, and certificate details separately instead of flattening them into a base URL, which keeps more run and mock configurations intact.
- Improved bundled CTRF reporting so coverage execution details now include spec-level coverage metrics and match operations back to the correct spec more reliably across absolute, relative, and normalized paths.
- Improved bundled backward-compatibility HTML reporting so breakages in shared specs are attributed to the shared spec that actually changed, instead of being misreported against a referring spec when only one consumer is affected.
- Substitutions to be lenient by default, i.e. missing variables now use auto-generated values, while enabling `strictMode` restores the previous behavior of failing instead of generating.
- Substitutions stored values and data lookups can reuse composite JSON objects and arrays, and unresolved substitutions now fall back to dictionary-backed generation when available.

## 2.48.0 (2026-06-18)

### Added

- Added support for running tests and mocks using examples with HTTP status `405 Method Not Allowed` and `415 Unsupported Media Type`, including examples loaded from externalized example files.
- Added MCP tool-provider hooks so enterprise runs can expose their shipped tools through `specmatic mcp`.

### Changed

- Improved OpenAPI handling for undeclared request variants by using valid XML placeholders for unsupported media types and by correctly handling schemas wrapped in a single `allOf`.

## 2.47.0 (2026-06-16)

### Changed

- Improved nested object query validation and example diagnostics so failure paths now point to the actual serialized query keys, including bracketed and array-style segments, instead of less accurate synthesized breadcrumbs.
- Improved OpenAPI source-location tracking for referenced schemas so validation failures can retain the original JSON pointer from the source file that defined the schema.
- Improved `specmatic config upgrade` output for legacy configurations by keeping global mock and test settings under top-level `specmatic.settings` instead of moving them into dependency or system-under-test sections.
- Updated bundled reporting and licensing flows so license-aware CLI operations can use `--debug` for trace logging while retaining backward-compatible support for the older `--log-level` flag.
- Improved bundled license CLI output with clearer success, warning, and error cues, including colorized level labels on ANSI-capable terminals.
- Load bad examples where the response is 422
- Make handling of collisions between scalar query param and query param object property names more pragmatic. No complaint if the type is the same, else a warning is printed, and the last declared parameter type is what is honored by Specmatic.
- Added support for nested objects and arrays in a query param object

## 2.46.5 (2026-06-11)

### Added

- Added an MCP server with tools for mock servers, contract-test execution, and backward-compatibility runs.

### Changed

- Improved backward-compatibility output for external `$ref` changes by preserving clearer source locations and more structured breakage details.
- Improved CTRF and filesystem-based report metadata handling so specification paths remain more reliable in federated and local-file reporting flows.
- Reduced delays and timeout risk during DNS resolution when shipped reporting flows connect to Specmatic Insights.

## 2.46.4 (2026-06-03)

### Changed

- Removed legacy stub-usage, test-coverage, and older HTML coverage report outputs in favor of the newer CTRF and HTML reporting flow.
- Improved backward-compatibility CTRF spec-path handling so reported paths are recorded relative to the repository root and remain stable across platforms.
- Improved externalized example loading coverage and diagnostics for command and test flows.

## 2.46.3 (2026-06-01)

### Changed

- Improved backward-compatibility diagnostics by surfacing source locations for a wider range of breaking changes, including XML, composed schemas, params, headers, request bodies, and external references.
- Improved OpenAPI example handling for object query parameters, form-urlencoded payloads, parameterized media types, and XML `oneOf` examples across validation, mocks, and command flows.
- Added stronger backward-compatibility coverage for composition-heavy and XML-heavy API definitions.

## 2.46.2 (2026-05-28)

### Added

- Added CTRF backward-compatibility report generation with richer per-operation change tracking and status details.

### Changed

- Improved backward-compatibility reporting for multi-spec runs so all checked specs are retained in generated BCC output.
- Added WIP-aware backward-compatibility handling so WIP scenarios can appear in reports and console output without being treated like ordinary breaking failures.
- Improved change tracking for referenced and recursive schemas so operation-level status is calculated more accurately.
