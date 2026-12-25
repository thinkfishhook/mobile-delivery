# Common Workflow

The Common Workflow is `.github/workflows/common-workflow.yml` in this repository: one reusable
GitHub Actions workflow that runs an app's stages, packages its Candidate and deploys it to
TestFlight internal testing. Each app calls it from one pinned line. Its jobs run in the app's
repository, on the app's runners, with the app's secrets.

For a walk-through, see [How a change ships](how-it-works.md). To set one up, see
[Adopt the Common Workflow](adopt.md).

## Call it

```yaml
name: Common Workflow
on:
  push:
    branches: [main]
  pull_request:
    branches: [main]
    types: [opened, synchronize, reopened, ready_for_review]
permissions:
  contents: read
jobs:
  common-workflow:
    name: Common Workflow
    permissions: { contents: write, actions: read, checks: read, issues: write, statuses: read }
    uses: thinkfishhook/mobile-delivery/.github/workflows/common-workflow.yml@FULL_RELEASE_SHA # v2.0.0
    with:
      branch: main
      runner: '["self-hosted", "macOS", "ARM64"]'
      light-runner: '["self-hosted", "macOS", "ARM64"]'
      delivery-enabled: ${{ vars.IOS_DELIVERY_ENABLED }}
    secrets:
      ASC_KEY_ID: ${{ secrets.ASC_KEY_ID }}
      ASC_ISSUER_ID: ${{ secrets.ASC_ISSUER_ID }}
      ASC_PRIVATE_KEY: ${{ secrets.ASC_PRIVATE_KEY }}
      IOS_DISTRIBUTION_P12_BASE64: ${{ secrets.IOS_DISTRIBUTION_P12_BASE64 }}
      IOS_DISTRIBUTION_P12_PASSWORD: ${{ secrets.IOS_DISTRIBUTION_P12_PASSWORD }}
      IOS_RECEIPT_TOKEN: ${{ secrets.IOS_RECEIPT_TOKEN }}
```

The full [example caller](https://github.com/thinkfishhook/mobile-delivery/blob/trunk/examples/common-workflow/.github/workflows/common-workflow.yml)
is the reference for job wiring. `mobile-delivery callerChecks` enforces these rules:

- **The job is named `Common Workflow`**, so its checks read `Common Workflow / <job>`.
- **One pin.** The `uses:` line names a full 40-character commit SHA, the same one every other
  mobile-delivery action in the repository uses. Pin a release or `trunk` commit, never a commit
  that only exists on a topic branch: when that branch is deleted, the pin stops resolving.
- **Exactly these permissions:** `contents: write`, `actions: read`, `checks: read`,
  `issues: write`, `statuses: read`. This is the union of what the jobs need. Each job lowers it
  to its own minimum.
- **Secrets by name.** `secrets: inherit` is refused.
- **No `build_environment`.** An app whose `.github/delivery.json` declares `build_environment`
  values stays on the split workflows, because stage jobs take no secrets.

## Inputs

| Input | Required | Default | Meaning |
| --- | --- | --- | --- |
| `branch` | Yes | | The delivery branch. Acceptance, Package and Deploy internal run only for pushes to it. |
| `runner` | Yes | | JSON `runs-on` value for jobs that run app checks. |
| `light-runner` | No | `"ubuntu-latest"` | JSON `runs-on` value for Signoff, a signed-off Commit stage and the reporters. |
| `acceptance-runner` | No | `runner` | JSON `runs-on` value for the Acceptance stage. |
| `package-runner` | No | `runner` | JSON `runs-on` value for Package and Deploy internal. |
| `delivery-enabled` | Yes | | `${{ vars.IOS_DELIVERY_ENABLED }}`. `false` skips Package and Deploy internal; any value other than `true` or `false` fails them with an owner action. |
| `commit-timeout-minutes` | No | `30` | Commit stage timeout. |
| `acceptance-timeout-minutes` | No | `180` | Acceptance stage timeout. Set it near the suite's real duration. |
| `package-timeout-minutes` | No | `60` | Package timeout. |
| `deploy-timeout-minutes` | No | `120` | Deploy internal timeout. |

A JSON `runs-on` value is a label (`'"macos-26"'`), a list of labels
(`'["self-hosted", "macOS"]'`) or a group (`'{"group": "ios", "labels": ["ARM64"]}'`). See
[Run the runners](runners.md#choosing-runners).

## Secrets

All are optional to the workflow, and required by the jobs that read them. Package and Deploy
internal check them before reserving anything.

| Secret | Read by |
| --- | --- |
| `ASC_KEY_ID`, `ASC_ISSUER_ID`, `ASC_PRIVATE_KEY` | Package, Deploy internal |
| `IOS_DISTRIBUTION_P12_BASE64`, `IOS_DISTRIBUTION_P12_PASSWORD` | Package |
| `IOS_PROFILE_BASE64` | Package with explicit profiles only |
| `IOS_RECEIPT_TOKEN` | Deploy internal |
| `IOS_BUILD_FILES` | Package, when `build_files` is declared |
| `IOS_EMBEDDED_PROFILES` | Package with explicit profiles and embedded targets |

[Delivery credentials](credentials.md) says what each one is and how to store it.

## Jobs

| Job | Runs when | Runner | Permissions | Concurrency |
| --- | --- | --- | --- | --- |
| Signoff | Every event | `light-runner` | contents, statuses read | |
| Commit stage | After Signoff | `light-runner` if signed off, otherwise `runner` | contents, statuses read | One per pull request or commit; a pull request update cancels the older run |
| Acceptance stage | Push to `branch`, after the Commit stage | `acceptance-runner` | contents read | Newest wins per branch; never cancels a running run |
| Package | Push to `branch`, after both stages, delivery not `false` | `package-runner` | contents write, actions read, issues write; `ios-delivery` environment | `ios-delivery` queue |
| Deploy internal | After Package sealed a package | `package-runner` | contents read, actions read, issues write; `ios-delivery` environment | `ios-delivery` queue |
| Report Package | Whenever Package ran (files or updates its issue) | `light-runner` | contents, actions, checks read; issues write | `mobile-delivery-reporting` queue |
| Report Deploy internal | Whenever Deploy internal ran | `light-runner` | the same | `mobile-delivery-reporting` queue |

Require `Common Workflow / Signoff` and `Common Workflow / Commit stage` for merges; see
[Protect the delivery branch](integrate.md#protect-the-delivery-branch).

The jobs check out this repository at the called commit through `job.workflow_sha`, which needs
runner 2.334.0 or newer.

### Signoff and the Commit stage

Signoff looks for a successful `signoff` commit status on the commit. If there is one, the
Commit stage passes on `light-runner` in seconds. Otherwise the Commit stage runs the
`commit` stage's commands on `runner`. See [Integrate a change](integrate.md#sign-off).

### The Acceptance stage

The Acceptance stage runs only for pushes to `branch`, after the Commit stage passes. Its
concurrency is newest wins: one running and one pending run per branch. A newer push replaces
the pending run, which then shows its Acceptance stage as cancelled and skips Package and Deploy
internal. A running Acceptance stage is never cancelled. See
[Decisions](decisions.md#d8-newest-wins-in-the-acceptance-stage-a-running-run-is-never-cancelled).

### Stage results

Every stage runs on a clean snapshot of the exact commit and passes the
[test gate](quarantine.md#the-test-gate). A failure leads with one `::error title=<Stage>::`
headline naming the failing tests or command, and writes a job summary with **What this
blocks**. Evidence is kept under `build/pipeline/<stage>` and `build/delivery` and uploaded for
90 days.

On a self-hosted runner, Acceptance and Package end by removing the `build` directory and stale
DerivedData; see [Disk space](runners.md#disk-space).

## Package and Deploy internal

Package needs both stages. Before reserving anything it:

1. checks that this is a push to `branch` and that the delivery switch is `true`;
2. checks that every credential it binds is set, including each declared build file and
   explicit extension profile, and that base64 entries decode;
3. asks the Actions API for this run's jobs, and requires both stages to have concluded `success`
   on this exact commit, in the newest attempt that ran them, with the same configuration digest
   Package builds from. `needs:` alone is not trusted;
4. checks that the commit is still the tip of `branch`. If not, it reports `skipped: superseded`.

It then reserves a build number, [resolves the signing profiles](provisioning.md), archives, signs and seals the package, and keeps it for 14 days.

Deploy internal uploads only the package this run sealed, found in the ledger by this run's
identity. It checks again that the commit is still the branch tip right before uploading, adds
the build to the internal group, writes the `deploy/testflight/<version>/<build>` receipt and
closes a red-streak issue if one is open. It never rebuilds.

Both hold the `ios-delivery` queue, shared with Reconcile deliveries and App Store release, so
they never run alongside each other. A failure leads with one headline: `Owner action: …` for
something only you can fix, otherwise the failure and the job to rerun. **Re-run failed jobs**
reruns only Package or Deploy internal; the stages do not run again, and a Package rerun reuses
the sealed package and its number. A reporter job then files or updates an issue for the failed
job; see [When something is red](when-red.md#issues).

### Build numbers

Package numbers every build `<commit count>.<attempt>`:

- the commit count is the Candidate's `git rev-list --count`;
- the attempt counts Common Workflow runs that packaged that commit, starting at 1.

Commit `e1fca49` of an app with 536 commits becomes build `536.1`. A new Common Workflow run of
the same commit takes `536.2`. **Re-run failed jobs** reuses the sealed `536.1`.

No app option changes this. Package stops with an owner action, before it reads or reserves
anything, when `.github/delivery.json` sets `build_numbering` to anything other than
`commit_count`. It fails when the checkout is shallow, or when a build of the marketing version
already sorts above `<count>.1`, and names that build. Earlier three-part builds such as `198.1.4`
sort below `536.1`, so moving to the Common Workflow needs no new marketing version.

See [Builds, receipts and records](records.md) for marketing versions, the ledger and receipts.

## Credentials

Every delivery credential lives in the app's `ios-delivery` environment. There is no other
choice: Package and Deploy internal always declare
`environment: { name: ios-delivery, deployment: false }`, and `callerChecks` refuses a caller
input such as `credential-scope`. [Delivery credentials](credentials.md) says what each key is,
which job reads it, where to get it and how to store it.

- **Limit `ios-delivery` to the delivery branch** with a custom deployment branch policy. GitHub
  then refuses any job that names the environment from another branch before it starts, and the
  engine refuses a Package or Deploy internal run that is not a push to the delivery branch.
- **Add each named secret to the environment:** `ASC_KEY_ID`, `ASC_ISSUER_ID`,
  `ASC_PRIVATE_KEY`, `IOS_DISTRIBUTION_P12_BASE64`, `IOS_DISTRIBUTION_P12_PASSWORD`,
  and `IOS_RECEIPT_TOKEN`. Add `IOS_BUILD_FILES` for app-specific files. Only explicit signing
  needs `IOS_PROFILE_BASE64` and, for embedded targets, `IOS_EMBEDDED_PROFILES`.
- **Reconcile deliveries, Check signing, App Store release and App Store rollout** read the same
  keys, so their jobs declare the same environment.
- **Pass each secret by name.** GitHub requires that for a reusable workflow. An environment
  secret takes precedence over a repository secret of the same name, so delete repository copies
  once the environment holds them.

GitHub creates a missing environment silently and passes an unset secret as an empty string. So
before it reads the ledger or reserves a number, each job checks every credential it binds. A gap
fails the job with one line that names the job, the environment and each missing secret, never a
value:

```text
✗ Package: `ios-delivery` environment is missing `ASC_KEY_ID` and `IOS_EMBEDDED_PROFILES` entry `com.example.app.Widget`.
```

Add the named secrets, then rerun the failed job. The stages do not run again.

## Not in the Common Workflow yet

- **Issues for red stages.** A red Commit or Acceptance stage on the delivery branch shows in the
  run and its summary, but opens no issue, unlike the split workflows' CI reporter.
- **`build_environment`.** Apps that need it stay on the split workflows.
- **Google Play.** There is no Android delivery path.

See [Roadmap and open questions](roadmap.md).
