# Product Entitlement Initialization in Specmatic

> **Provenance:** Reverse-engineered from the current Specmatic working changes. No originating issue or product brief was supplied. This spec records the behavior evidenced by those changes and tests; open decisions are called out separately.

## Problem Statement

The license runtime now requires a process to establish a selected product entitlement before commercial utilization can be evaluated. Specmatic's CLI, programmatic HTTP stub, and JUnit support are open-source entry points. If these entry points do not identify themselves as the open-source product during initialization, license utilization can fail because no active entitlement is selected.

## Solution

Make the product entitlement an explicit input to Specmatic lifecycle initialization. Each current Specmatic entry point passes `LicensedProduct.OPEN_SOURCE` before licensing and telemetry setup. The root CLI command also exposes its product entitlement so command-line configuration can establish it before child commands are configured. This lets the open-source application use OSS features while preserving the license runtime's process-wide product identity.

## User Stories

1. As a Specmatic CLI user, I want the executable to identify itself as the open-source product before commands run, so that OSS feature utilization has a selected entitlement.
2. As a Specmatic CLI user, I want the root command to expose its product entitlement, so that command-line setup can bind the right product before configuring subcommands.
3. As a programmatic Specmatic user, I want lifecycle initialization to receive the product entitlement explicitly, so that embedded applications do not rely on an implicit product identity.
4. As a user of Specmatic's HTTP stub, I want stub initialization to select the open-source entitlement, so that later stub activity can use OSS features without an unset entitlement.
5. As a JUnit 5 user, I want the test support lifecycle to select the open-source entitlement, so that test execution uses the same license context as the OSS application.
6. As a Specmatic maintainer, I want lifecycle initialization to set the entitlement before telemetry setup, so that licensing code sees the product identity from the start of the initialized lifecycle.
7. As a Specmatic maintainer, I want executor identity and product entitlement to be initialized together, so that runtime metadata has consistent execution and product context.
8. As an embedding application developer, I want lifecycle initialization to require an entitlement argument, so that every caller must make its product identity explicit.
9. As a Specmatic maintainer, I want repeated initialization with the same entitlement to remain safe, so that the CLI bootstrap and lifecycle can both establish the same OSS identity.
10. As a maintainer updating the license API, I want Specmatic and reporter dependencies to use versions that expose the selected-entitlement API, so that consumers compile against the new lifecycle contract.

## Behavioral Requirements

1. Both public lifecycle initialization overloads accept a `LicensedProduct` entitlement in addition to the executor and configuration or command-line arguments.
2. Lifecycle initialization calls the license resolver to set the entitlement inside its initialization lock, before configuring executor metadata and telemetry.
3. The Specmatic executable passes `LicensedProduct.OPEN_SOURCE` when it initializes the lifecycle for JAR execution.
4. The root Specmatic CLI command implements `SetsSelectedProductEntitlement` and reports `LicensedProduct.OPEN_SOURCE`.
5. CLI construction reads the root command's entitlement and passes it to the license resolver before configuring core subcommands.
6. The HTTP stub initializes the lifecycle with `Executor.PROGRAMMATIC` and `LicensedProduct.OPEN_SOURCE`.
7. JUnit 5 support initializes the lifecycle with `Executor.PROGRAMMATIC` and `LicensedProduct.OPEN_SOURCE`.
8. Current OSS entry points continue to use their existing configuration-loading behavior while adding entitlement initialization.
9. The application and lifecycle tests reflect the new explicit lifecycle argument; the CLI command test confirms that the root command exposes the OSS entitlement.
10. Specmatic's Gradle configuration uses the updated Gradle plugin and Specmatic reporter versions required by the consuming changes.

## Implementation Decisions

- The lifecycle API takes the selected entitlement as an explicit parameter for both initialization forms: argument-list based and configuration based.
- The lifecycle owns binding the passed entitlement through the license resolver.
- The open-source executable, HTTP stub, and JUnit 5 integration all pass `LicensedProduct.OPEN_SOURCE`.
- The root command implements the shared `SetsSelectedProductEntitlement` contract.
- CLI bootstrap obtains the root command's entitlement through `requireSelectedProductEntitlement` and sets it before core subcommand configuration.
- Existing executor selection remains in place; the entitlement is an additional input.
- The Specmatic build updates its Gradle plugin to 0.15.50 and reporter dependency to 0.3.67.

## Testing Decisions

Tests should observe lifecycle and command behavior through public or module-facing seams rather than assert private helper structure.

| Seam | Module | Behavior covered | Current coverage limits |
| --- | --- | --- | --- |
| Root `SpecmaticCommand` | `application` | Command implements the entitlement contract and selects OSS | Does not verify lifecycle binding |
| `SpecmaticLifecycle.initialize` | `core` | Lifecycle accepts the selected entitlement while preserving configuration initialization | Existing changed tests update call sites and verify configuration behavior, but do not assert the resolver's selected entitlement |
| Application bootstrap | `application` | JAR startup passes the OSS entitlement and CLI setup binds the root command entitlement | Current added test checks command identity, not the full bootstrap path |
| HTTP stub construction | `core` | Programmatic stub initialization supplies OSS identity | No new direct assertion is present in the diff |
| JUnit 5 support initialization | `junit5-support` | JUnit support supplies OSS identity | No new direct assertion is present in the diff |

Prior art: Specmatic uses JUnit Jupiter and AssertJ for module tests. Existing lifecycle tests verify configuration-path behavior; the application test uses the root command as the seam for CLI product identity.

## Out of Scope

- Adding commercial Specmatic entry points or selecting commercial products.
- Changing which Specmatic features are classified as OSS or commercial.
- Changing license validation, entitlement catalog, rate limits, license fetching, or utilization payloads.
- Changing executor selection or telemetry configuration beyond initializing product identity before those steps.
- Changing reporter behavior beyond using the updated reporter dependency where needed to compile against the entitlement API.

## Further Notes

### Open decisions and risks

1. **Lifecycle API compatibility:** The old initialization signatures are replaced with signatures requiring a product entitlement. External callers must update. Confirm whether source compatibility is intentionally broken or whether a compatibility overload should remain.
2. **Commercial embedding contract:** All entry points in this diff select OSS. Document how a future commercial embedding application supplies its product entitlement and how provider identity interacts with it.
3. **Duplicate bootstrap binding:** The executable lifecycle sets OSS during startup, and command-line construction also sets the root command's OSS entitlement. Repeated same-product selection is expected to be idempotent; confirm whether both bindings are needed.
4. **Lifecycle assertions:** The changed lifecycle tests do not directly assert that the resolver received the entitlement. Add coverage at the lifecycle seam if that is a required acceptance criterion.
5. **Dependency scope:** The Gradle plugin and reporter version bumps accompany the consumer integration. Confirm whether they belong in the same change as lifecycle entitlement binding.
