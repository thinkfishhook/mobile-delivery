# Command line

`mobile-delivery` is the engine behind every workflow and action. The same commands run on your
Mac and in Actions: a flag on your Mac is an environment variable in a composite action.

## Install

Each release attaches `mobile-delivery-v<version>.zip` and a `.zip.sha256` checksum. The zip
holds:

| Path | Contents |
| --- | --- |
| `bin/mobile-delivery` | The launcher |
| `lib/` | The engine |
| `share/review/` | The local pre-push review hook |
| `share/report-failure/` | The issue reporter |
| `share/docs/` | These pages, as Markdown |

It needs **Java 21**. `signoff` and `bootstrap` also need an authenticated **GitHub CLI**. Run it
from the app's repository root. See [Adopt the Common Workflow](adopt.md#1-install-the-command-line-tool).

A failure prints `Delivery stopped: <reason>` and exits with status 1.

## Everyday commands

### `stage`

```bash
mobile-delivery stage commit [--sha <commit>] [--config <path>]
mobile-delivery stage acceptance [--sha <commit>] [--config <path>]
```

Runs one stage's commands on a clean temporary snapshot of the commit, then checks its test
reports against the test gate. Uses the Xcode in `delivery.json`, finding a matching install if
the default differs.

| Flag | Environment | Default |
| --- | --- | --- |
| `--sha` | `DELIVERY_SHA` | The pull request head, the pushed commit, or `HEAD` |
| `--config` | `DELIVERY_CONFIG` | `.github/delivery.json` |

Evidence goes to `build/pipeline/<stage>`. `stage summary <commit|acceptance> --outcome <outcome>`
reports a stage job that stopped before it could report itself; the composites call it.

### `signoff`

```bash
mobile-delivery signoff [--sha <commit>] [--config <path>] [--repo <owner/repo>]
mobile-delivery signoff check [--sha <commit>] [--repo <owner/repo>] [--output <file>]
```

`signoff` runs the Commit stage on the commit, then posts a successful `signoff` commit status.
It refuses a commit GitHub doesn't have. `signoff check` writes `signed-off=true` or
`signed-off=false` to `--output` (`GITHUB_OUTPUT` in Actions). `--repo` defaults to
`GITHUB_REPOSITORY`, or the checkout's GitHub remote. See [Sign off](integrate.md#sign-off).

### `callerChecks`

```bash
mobile-delivery callerChecks [owner/repo]
```

Validates every workflow in the app that calls mobile-delivery: one coherent pin, the exact
permissions, job names, named secrets, and the rules each workflow's triggers must follow.
`owner/repo` is the mobile-delivery repository the callers should name, by default
`thinkfishhook/mobile-delivery`.

### `validate`

```bash
mobile-delivery validate
```

Checks `.github/delivery.json` against the [schema](configuration.md) and reports every problem
with the key to change.

### `verify`

```bash
mobile-delivery verify
```

Runs every stage in order as one gate, as the split workflows' `verify` action does.

### `archive-local`

```bash
mobile-delivery archive-local --sha <commit> --profile <path> --identity <SHA-1> \
  --version <YY.MM.RR> --build <count.attempt> --output <new directory> \
  [--extension-profile <bundle ID>=<path>]...
```

Builds and checks a signed archive and IPA on your Mac, without delivering anything. See
[Archive locally](local-archive.md).

### `bootstrap`

```bash
mobile-delivery bootstrap --asc-config <asc config JSON> --p12 <file> \
  --p12-password-file <file> --profile <file> [--secret-scope environment|repository]
```

Stores the six Apple and signing secrets with `gh`: `ASC_KEY_ID`, `ASC_ISSUER_ID`,
`ASC_PRIVATE_KEY`, `IOS_DISTRIBUTION_P12_BASE64`, `IOS_DISTRIBUTION_P12_PASSWORD` and
`IOS_PROFILE_BASE64`. It reads the App Store Connect key from an `asc` CLI configuration file.
`--secret-scope` defaults to `environment`, which writes to `ios-delivery`. Set the receipt token
yourself; see [Delivery credentials](credentials.md).

## Commands the workflows run

You rarely run these yourself. They are listed so a log line makes sense.

| Command | Used by | Does |
| --- | --- | --- |
| `package prepare --branch <branch>` | Package | Proves the stages passed, reserves, archives, signs and seals, or skips a superseded commit |
| `package summary` | Package | Reports a Package job that stopped early |
| `deploy internal --branch <branch>` | Deploy internal | Uploads this run's sealed package and writes the receipt |
| `deploy summary internal` | Deploy internal | Reports a Deploy internal job that stopped early |
| `selectXcode` | Every stage | Selects the configured Xcode for the job's later steps |
| `runnerCleanup` | Acceptance, Package | Removes `build` and stale DerivedData on self-hosted runners |
| `installAsc` | Package, Deploy internal | Installs the pinned App Store Connect CLI |
| `verifySigning` | Check signing | Checks the certificate and profiles |
| `setupAndroid` | Kotlin Multiplatform apps | Installs `android_packages` |
| `gate`, `jobPolicy`, `configureComposite`, `compositeSummary` | Every action | Validate the job and report its result |
| `sweep`, `audit` | Reconcile deliveries | The `reconcile` and `audit` operations |
| `appStoreRelease`, `appStorePreflight`, `rolloutControl` | App Store workflows | Submit, check readiness, control the rollout |
| `startRun`, `buildBeta`, `uploadBeta`, `finishRun` | Legacy `testflight` action | The all-in-one delivery |
| `selectSplit`, `verifySource`, `preparePackage`, `deployPackage` | `ci`, `testflight-deploy` actions | The split workflows |
| `workflowChecks` | This repository's Check | Validates mobile-delivery's own workflows |

## Environment variables

Every flag above has an environment variable, and the composite actions set them. The ones you
might set yourself:

| Variable | Meaning |
| --- | --- |
| `DELIVERY_CONFIG` | Path to the configuration, instead of `.github/delivery.json` |
| `DELIVERY_SHA` | The commit to work on |
| `DELIVERY_BUILD_FILES` | For `archive-local`: the JSON object of build files, as `IOS_BUILD_FILES` |
| `DEVELOPER_DIR` | The Xcode to use; `selectXcode` sets it |
| `IOS_DELIVERY_ENABLED`, `IOS_APPSTORE_ENABLED` | The [switches](credentials.md#switches) |
