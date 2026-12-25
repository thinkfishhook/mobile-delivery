# Actions and workflows

mobile-delivery publishes one reusable workflow and a set of composite actions. An app pins all of
them to the same commit SHA. The Common Workflow uses the stage actions internally; the other
workflows an app keeps call actions directly.

## Workflows an app keeps

| Workflow file | Name | Triggers | Calls |
| --- | --- | --- | --- |
| `common-workflow.yml` | Common Workflow | Push and pull request to the delivery branch | The [Common Workflow](common-workflow.md) |
| `reconcile.yml` | Reconcile deliveries | Schedule, dispatch | `reconcile` with `reconcile` or `audit` |
| `check-signing.yml` | Check signing and App Store readiness | Dispatch | `reconcile` with `verify-signing` or `app-store-preflight` |
| `app-store-release.yml` | App Store release | Weekly schedule, dispatch | `app-store-release` |
| `app-store-rollout.yml` | App Store rollout | Dispatch | `app-store-rollout` |

The [Common Workflow example](https://github.com/thinkfishhook/mobile-delivery/tree/trunk/examples/common-workflow/.github)
has all five. The examples are the reference for each caller's triggers, permissions and
bindings, and `mobile-delivery callerChecks` checks them.

Every job that reads delivery credentials declares
`environment: { name: ios-delivery, deployment: false }`. Package, Deploy internal, Reconcile
deliveries, Check signing and App Store release share the `ios-delivery` concurrency queue
(`queue: max`, never cancelled). App Store rollout has its own queue, `ios-rollout`, so a pause
never waits behind a delivery.

## Composite actions

Each action is `thinkfishhook/mobile-delivery/<directory>@<SHA>`. Inputs marked * are required.

### Stage actions

The Common Workflow calls these. Apps don't.

| Directory | Inputs | Does |
| --- | --- | --- |
| `signoff-check` | `github-token` | Outputs `signed-off` |
| `commit-stage` | `github-token` | Runs the Commit stage, or passes a signed-off commit; outputs `signed-off`, `configuration` |
| `acceptance-stage` | | Runs the Acceptance stage; outputs `configuration` |
| `package` | `branch`*, `delivery-enabled`*, `github-token`, `asc-key-id`*, `asc-issuer-id`*, `asc-private-key`*, `distribution-p12`*, `distribution-p12-password`*, `provisioning-profile`, `build-files`, `embedded-profiles`, `commit-configuration`*, `acceptance-configuration`* | Package |
| `deploy-internal` | `branch`*, `delivery-enabled`*, `github-token`, `asc-key-id`*, `asc-issuer-id`*, `asc-private-key`*, `receipt-token`* | Deploy internal |
| `report-failure` | `role`* (`ci`, `package` or `deploy`), `operation-job`*, `integration-branch`*, `github-token` | Files, updates or closes the job's issue |

### Records and release

| Directory | Inputs | Does |
| --- | --- | --- |
| `reconcile` | `branch`*, `dispatch`, `delivery-enabled`*, `appstore-enabled`, the App Store Connect key, `receipt-token`, `distribution-p12`, `distribution-p12-password`, `provisioning-profile`, `embedded-profiles`, `github-token` | `reconcile`, `audit`, `verify-signing` or `app-store-preflight`, chosen by `dispatch.operation` |
| `app-store-release` | `branch`*, `dispatch`, `appstore-enabled`*, the App Store Connect key, `receipt-token`*, `github-token` | Submits the newest eligible build (`promote`, with `reason` and `rollout`: `phased` or `all`) |
| `app-store-rollout` | `branch`*, `dispatch`*, `appstore-enabled`*, the App Store Connect key | `pause`, `resume` or `release-to-all`, with a `reason` |

"The App Store Connect key" is `asc-key-id`, `asc-issuer-id` and `asc-private-key`.

### Split workflows

These run the older setup, where an app's own workflows verify, package and deploy. They remain
supported.

| Directory | Inputs | Does |
| --- | --- | --- |
| `verify` | | Pull request verification: every stage, no secrets |
| `ci` | `branch`*, `ci-workflow` (default `ci.yml`), `delivery-enabled`*, `github-token`, the App Store Connect key, the signing inputs, `build-files`, `embedded-profiles` | Verifies an integration push, then prepares and seals its package |
| `testflight-deploy` | as `ci`, plus `receipt-token`* | Uploads the upstream CI package, or builds a manually chosen branch |
| `testflight` | `branch`*, `dispatch` (`deliver` or `retry`), `delivery-enabled`*, the App Store Connect key, the signing inputs, `receipt-token`*, `embedded-profiles`, `github-token` | The legacy all-in-one action. No `build-files`. |
| `select-xcode` | | Selects the configured Xcode for the caller's later steps |

Signing requires `distribution-p12` and `distribution-p12-password`. [Profile discovery](provisioning.md)
uses the team key. Explicit mode also takes `provisioning-profile` and any `embedded-profiles`. The [examples](https://github.com/thinkfishhook/mobile-delivery/tree/trunk/examples)
directory has complete split setups: `quickstart` (marked templates), `xcode`, `kmp` (Kotlin
Multiplatform) and `legacy`.

### Optional

| Directory | Inputs | Does |
| --- | --- | --- |
| `ai-review` | `branch`*, `provider` (`codex` or `claude`), `model`*, `provider-api-key`*, `github-token` | API-based review of each landed push; see [Code review](review.md#hosted-review) |

## Validation

Every action checks the job it runs in before doing anything: its trigger, its permissions, its
pins and its switch. A misconfigured caller fails with the setting to change. Run
`mobile-delivery callerChecks` to find these problems before pushing.
