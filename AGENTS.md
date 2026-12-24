# Instructions

## Pull requests
The PR body is this repository's `.github/PULL_REQUEST_TEMPLATE.md` with the blanks filled. Keep the HTML comments and template headings. Do not add extra `##` sections. Append `N/A` to irrelevant checklist items.

## Running gradle commands
- When running a focused test, be sure to use the fully qualified test class name in the gradle command, e.g. `./gradlew test --tests "com.example.TestClass"`

## Picocli commands
- Create Picocli `CommandLine` instances with `specmaticCommandLine(command)` instead of raw `CommandLine(command)` so execution errors go through `SpecmaticExecutionExceptionHandler`. Enforced by the `checkCommandLineExceptionHandler` Gradle task.

## Project structure

The following is a list of directories and the gradle modules that they contain:
- directory: 'core', module: 'specmatic-core'
- directory: 'application', module: 'specmatic-executable'
- directory: 'junit5-support', module: 'junit5-support'

Create temp files locally in the "temp" directory as it is ignored by git.

## Transient HTTP stubs
`HttpExpectations.withMatchingStub` must pass the queued `HttpStubData` instance to `utilizeMock`. `matches()` stages matcher utilization state on that object's `stubMatcher`; `utilize()` commits it. One-shot removal is referential (`===`) on the same instance. Fill or copy the HTTP response only for serving (`withServedPartialResponse` / `withResponse`), not as the object given to `utilizeMock`.

## Examples

- When changing mock matching, trace both example selection and spec fallback. Verify a matching example, a request that misses every example but satisfies the spec, and a request that violates the spec. Assert whether each response comes from an example, generation, or rejection. Preserve configured strict-mode behavior.

- ScenarioStub is the authoritative model for scenario example data; keep distinct enclosing or destination file context in its existing higher-level owner.
- Update `external_example.yaml` and `external_examples.schema.json` when serialized external example fields or their schema change. Changes to implementation methods alone do not change these schemas.

## Conformance expectations

When supported behavior changes, check and update the affected conformance expectations in `conformance-tests/src/test/resources/specs`, including stale expected-failure markers. Verify the affected cases and run the Docker conformance suite locally as documented in `conformance-tests/README.md` before relying on post-merge conformance results.
