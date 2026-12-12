# Common Workflow

A change becomes a release through named stages. Each stage is a job, and the job name is
the stage name, so a red box says which gate stopped the commit.

| Stage | Runs | Gates | Target |
| --- | --- | --- | --- |
| Commit stage | Format, lint, static analysis, compile, unit tests | Integration | Under about 10 minutes |
| Acceptance stage | UI and integration tests on the integration tip | Promotion | Newest tip wins |
| Package | Reserve, sign and seal one package of a Candidate | Deployment | A few minutes |
| Deploy internal | Upload that sealed package to the TestFlight internal group | — | A few minutes |

The Commit stage gates the merge or push. Slow UI tests never block integration; they
decide whether the commit is a Candidate that may be promoted. Only a Candidate is
packaged, so no build number is reserved for a commit that a newer push superseded.

## Vocabulary

The [glossary](glossary.md) defines every word the Common Workflow's messages use. This table maps
the stage names to each store.

| Term | Meaning | Apple today | Google Play (future adapter) |
| --- | --- | --- | --- |
| Change | A commit or pull request proposing new source | Same | Same |
| Signoff | A successful `signoff` commit status recording that the Commit stage passed locally on that exact commit | Same | Same |
| Commit stage | Fast checks that gate integration | Same | Same |
| Acceptance stage | Slow checks on the integration tip that gate promotion | Same | Same |
| Package | One signed, sealed build of a verified commit | IPA artifact from the Common Workflow's Package job or `ci.yml` | AAB |
| Candidate | A commit that passed every stage and may be promoted | — | — |
| Audience | Who can install a package | TestFlight internal group, then App Store | Internal, closed, open testing, production tracks |
| Promotion | Moving a Candidate's package to a wider Audience | App Store submission | Track promotion |
| Hold | An open issue that blocks promotion of a package | `testflight-hold` issue | Same issue, applied to track promotion |
| Rollout | Gradual release to the widest Audience | Phased release: pause, resume, release to all | Staged rollout percentage, halt, resume |
| Receipt | A tag recording what was delivered | `deploy/testflight/…`, `submit/appstore/…`, `deploy/appstore/…` | Equivalent tags |

## Configure the stages

Split `verification` in `.github/delivery.json` into stages. Each stage has `commands`,
`test_reports` and optional `evidence`, with the same rules as the flat list. Give each
stage its own report paths. See the [Common Workflow example](../examples/common-workflow/.github/delivery.json).

```json
"verification": {
  "stages": {
    "commit": { "commands": [["swiftlint", "lint", "--strict"], ["xcodebuild", "test", "…", "-testPlan", "UnitTests"]], "test_reports": ["build/tests/UnitTests.xcresult"] },
    "acceptance": { "commands": [["xcodebuild", "test", "…", "-testPlan", "UITests"]], "test_reports": ["build/tests/UITests.xcresult"] }
  }
}
```

The flat `verification.commands` list still works and means what it always did: it is
the whole Commit stage, and the Acceptance stage is empty. `verify`, `ci` and `testflight`
run every stage in order as one gate, so packaging still requires everything to pass.

### Quarantine a test

The test gate fails a stage when any test fails or is skipped. To leave a test out while it
is fixed, list it under the stage's `quarantine` with the reason, as `Target/Class` or
`Target/Class/method`:

```json
"acceptance": {
  "commands": [["bash", "scripts/acceptance.sh", "-resultBundlePath", "build/tests/UITests.xcresult"]],
  "test_reports": ["build/tests/UITests.xcresult"],
  "xcodebuild_wrappers": ["scripts/acceptance.sh"],
  "quarantine": [
    { "test": "AppUITests/LoginTests/testSignIn", "reason": "Emulator timeout, run 48623770745" }
  ]
}
```

Each stage command that runs `xcodebuild` (also through `env` or `xcrun`) gets one
`-skip-testing:<test>` argument per entry. A script or Swift tool that runs `xcodebuild`
itself gets them only when the stage lists its path under `xcodebuild_wrappers`, and it must
pass its extra arguments on to `xcodebuild test`. Every other command, such as a lint
script, runs exactly as written. A quarantine in a stage with no `xcodebuild` command or
wrapper is refused, so it can never quietly do nothing. The test does not run, so nothing is
skipped and the gate stays strict for every other test. The stage headline counts the
quarantine (`1 command passed; 36 tests passed; 15 quarantined.`) and the job summary lists
each test with its reason. Remove an entry once its test passes again. An `XCTSkip` inside
the test is not needed and still fails the gate if the test runs.

## Run a stage

The same engine command runs on a Mac and in Actions. Flags work locally; the composites
pass the same options through environment variables.

To run it on a Mac, download `mobile-delivery-<version>.zip` from the release your app
pins, unzip it somewhere stable and put its `bin` on your `PATH`. It needs Java 21 and, for
`signoff`, an authenticated `gh`. A stage uses the Xcode named by `xcode` in
`.github/delivery.json`: if your default Xcode is another version, it uses a matching
install under `/Applications`, such as `Xcode_26.6.app`, and stops naming the installed
versions when there is none.

```sh
mobile-delivery stage commit              # HEAD, in a clean temporary worktree
mobile-delivery stage acceptance --sha <commit>
mobile-delivery signoff                   # Commit stage on HEAD, then post the status
mobile-delivery signoff check --sha <commit>
```

Stages always run on a clean snapshot of the exact commit, so uncommitted files never
count. A failure prints one `::error title=<Stage>::` headline naming the failing tests or
command, writes a job summary with **What this blocks**, and keeps logs, test reports,
`result.json` and `run-summary.json` under `build/pipeline/<stage>` and `build/delivery`.

### Runner problems

Some failures are the Mac's, not the change's: a simulator that could not launch the
test runner (every failure is a launch error, so no tests ran) or a full disk. The headline
then reads `Runner <name> needs attention: <cause> (<n> GB free)`, so the 6:30 AM glance
says to log in to the runner rather than read code. These count as infrastructure failures
and never open a red-streak incident. Re-run the job once; if it fails the same way, fix the
runner. Every stage run also warns, as an annotation and in the job summary, when the
runner has under 20 GB free.

### Package plugins and macros

Xcode refuses a package build plugin or macro whose fingerprint changed until someone
approves it on that Mac, as after a SwiftLint plugin update. Runners have nobody to approve
it, so Package's archive and every stage command that runs `xcodebuild` (also through
`env` or `xcrun`) get `-skipPackagePluginValidation -skipMacroValidation`. So does a script
or Swift tool listed in the stage's `xcodebuild_wrappers`, which passes them on. Another
script that runs `xcodebuild` must pass both flags itself.
`Package.resolved` still pins each package's exact version; review a bump in its commit.

## Signoff is local CI

`mobile-delivery signoff` refuses a commit GitHub does not have yet, runs the Commit stage
on it, and posts a successful `signoff` status on that SHA. The context matches
[gh-signoff](https://github.com/basecamp/gh-signoff), so either tool counts. A rebase
creates new commits, which have no signoff until you run it again.

In Actions the Commit stage follows one rule: a commit with a successful `signoff` status
passes on the `light-runner` in seconds; any other commit, such as a Dependabot update, a
push that skipped hooks or a GitHub rebase, runs the Commit stage on the configured runner.

Sign off before the event that runs the Common Workflow. Pushing a topic branch with no open pull
request does not run it. Two models coexist, chosen per change:

- **Model A, direct push.** Push the commit to a topic branch, run `signoff`, then
  fast-forward the integration branch to that commit.
- **Model B, pull request.** Push the topic branch, run `signoff`, then open the pull
  request. For a later update to an open pull request, the Commit stage may start before
  your signoff; let it run, or re-run the workflow after signing off. **Update branch**
  with rebase also makes a new head with no signoff: its Commit stage runs in full, and
  the run for the replaced head is cancelled.

Commits from forks never run on app runners. A maintainer can review one and sign it off.

### Protect the integration branch

Both models work under two rulesets on `main` and these repository settings: rebase
merging only, auto-merge allowed, and head branches deleted after merge.

- **History.** Block deletion and force pushes, and require linear history. No bypass.
- **Commit stage.** Require the `Common Workflow / Commit stage` check from GitHub Actions. Let
  the repository admin role bypass it always, so a Model A fast-forward lands without it.
  The push then runs the stage, which a signed-off commit passes in seconds.

Do not require the `signoff` status. A required check applies to pull request merges as
well as pushes, and auto-merge never uses a bypass, so a rebased or Dependabot pull request
would wait for a signoff nobody runs. Without that rule an admin can push an unsigned
commit. Its Commit stage then runs in Actions on `runner`, and a failure stops Package for
that commit, but `main` stays red until a fix lands.

## Call the Common Workflow

Apps call the shared workflow with one pinned line. Upgrading every app is one pin bump,
grouped with the other mobile-delivery actions by Dependabot. See the
[example caller](../examples/common-workflow/.github/workflows/common-workflow.yml).

```yaml
jobs:
  common-workflow:
    name: Common Workflow
    permissions: { contents: write, actions: read, checks: read, issues: write, statuses: read }
    uses: thinkfishhook/mobile-delivery/.github/workflows/common-workflow.yml@FULL_RELEASE_SHA
    with:
      branch: main
      runner: '"macos-26"'
      light-runner: '"ubuntu-latest"'
      delivery-enabled: ${{ vars.IOS_DELIVERY_ENABLED }}
    secrets:
      ASC_KEY_ID: ${{ secrets.ASC_KEY_ID }}
      # …each named delivery secret, as in the example
```

`runner`, and the optional `acceptance-runner` and `package-runner`, are JSON `runs-on`
values: a label, a list of labels, or a `{"group": …, "labels": […]}` object. The optional
`light-runner`, default `"ubuntu-latest"`, runs the jobs that run no app checks: Signoff, a
signed-off Commit stage and the two reporters. Set it to self-hosted labels to keep every job
off GitHub-hosted runners; it then queues behind the app's checks on a busy runner. The jobs
render as `Common Workflow / Signoff`, `Common Workflow / Commit stage`,
`Common Workflow / Acceptance stage`, `Common Workflow / Package` and `Common Workflow / Deploy internal`.
Require `Common Workflow / Commit stage` for merges. The shared jobs check out this repository at
the called commit with `job.workflow_sha`, which needs runner v2.334.0 or newer.

On a self-hosted runner, Acceptance and Package end by removing the workspace's `build`
directory and the Xcode DerivedData folders built from that checkout or from a stage's
temporary `delivery-source-*` snapshot that is gone, after their evidence is retained. Each
stage builds in a fresh snapshot, so without this every run leaves a new DerivedData folder:
on Drippy's runner host about 3 GB per Acceptance. It looks where Xcode's `IDECustomDerivedDataLocation` setting points,
otherwise under `~/Library/Developer/Xcode/DerivedData`, and says how many folders it found. Other workspaces, running jobs and Xcode's shared caches stay. The step prints the
free space left and warns under 20 GB, so a filling runner host shows in the run before a
build fails with `No space left on device`. The next Acceptance builds from scratch.

The caller job grants the union of the jobs' permissions; each job lowers them to its own
minimum. The stage jobs read only contents and statuses and never receive a secret or the
`ios-delivery` environment. Package and Deploy internal are the only jobs that bind the
named secrets. Pass each secret by its own name; `secrets: inherit` is refused.

`build-files` and `embedded-profiles` become the optional `IOS_BUILD_FILES` and
`IOS_EMBEDDED_PROFILES` secrets, with the same JSON. Apps that declare `build_environment`
values keep `ci.yml` and `testflight-deploy.yml`: stage commands would need those values,
and the stage jobs take no secrets. `callerChecks` refuses such a Common Workflow caller.

The Acceptance stage runs only for pushes to `branch`, after the Commit stage passes. Its
concurrency is newest wins: one run and one pending run per branch, and a newer push
replaces the pending one. The replaced run shows its Acceptance stage as cancelled and
skips Package and Deploy internal.

## Credentials

Fish Hook apps keep every delivery credential in the `ios-delivery` environment. There is
no other choice: Package and Deploy internal always declare
`environment: { name: ios-delivery, deployment: false }`, and `callerChecks` refuses a
caller input such as `credential-scope`.

- Restrict `ios-delivery` to the integration branch, `main`, with a custom deployment branch
  policy. This is the standard. GitHub then refuses any job that names the environment from
  another branch before it starts, and the engine refuses a Package or Deploy internal run
  that is not a push to the integration branch.
- Add each named secret to the environment: `ASC_KEY_ID`, `ASC_ISSUER_ID`,
  `ASC_PRIVATE_KEY`, `IOS_DISTRIBUTION_P12_BASE64`, `IOS_DISTRIBUTION_P12_PASSWORD`,
  `IOS_PROFILE_BASE64` and `IOS_RECEIPT_TOKEN`, plus the secrets the caller composes into
  `IOS_BUILD_FILES` and `IOS_EMBEDDED_PROFILES`. [Delivery credentials](credentials.md)
  says what each key is, which job reads it, where to get it and how to store it.
- Reconcile deliveries, Check signing, App Store release and App Store rollout read the same keys, so their jobs
  declare the same environment.
- The caller still passes each secret by its own name; GitHub requires that for a reusable
  workflow. An environment secret takes precedence over a repository secret of the same
  name, so a repository copy is used only when the environment lacks that name. Delete the
  repository copies once the environment holds them.

GitHub creates a missing environment silently and passes an unset secret as an empty string.
So before it reads the ledger or reserves a number, each job checks that it runs for a push
to the integration branch and that every credential it binds is non-empty, including each
declared build file input and extension profile. A gap fails the job with one line that
names the job, the environment and each missing secret, never a value:

```text
✗ Package: `ios-delivery` environment is missing `ASC_KEY_ID` and `IOS_EMBEDDED_PROFILES` entry `com.example.app.Widget`.
```

Add the named secrets, then rerun the failed job. The stages do not run again.

## Package and Deploy internal

`Package` needs the Commit stage and the Acceptance stage. Before reserving anything it
asks the Actions API for this run's jobs and requires both stages to have concluded
`success` on this exact commit, in the newest attempt that ran them, with the same
configuration digest Package builds from. `needs:` alone is not trusted. Package then
reserves, signs and seals the package exactly as `ci.yml` does and retains it for 14 days.

### Build numbers

Package numbers every build `<commit count>.<attempt>`: the Candidate's
`git rev-list --count` and its submission attempt for that commit, starting at 1. Commit
`e1fca49` of an app with 536 commits becomes build `536.1`. A new Common Workflow run of the same
commit takes `536.2`; **Re-run failed jobs** reuses the sealed `536.1`. No app option
changes this. Package stops with an owner action, before it reads or reserves anything,
when `.github/delivery.json` sets `build_numbering` to anything other than `commit_count`,
and fails when the checkout is shallow or when an existing build of the marketing version
already sorts above `<count>.1`, naming that build. Earlier three-component builds such as
`198.1.4` sort below `536.1`, so an app moving to the Common Workflow needs no new version.

`Deploy internal` needs Package. It uploads only the package this run sealed, found in the
ledger by this run's identity, re-checks that the commit is still the branch tip right
before upload, writes the `deploy/testflight/<version>/<build>` receipt and closes a
red-streak incident, as automatic deployment does. It never rebuilds.

Both jobs run only for a push to `branch` and hold the `ios-delivery` queue shared with
Reconcile deliveries and App Store jobs. `delivery-enabled: false` skips both; any value other than
`true` or `false` fails them with an owner action. A commit that is no longer the branch tip
is reported as `skipped: superseded`, never cancelled. A failure leads with one headline:
`Owner action: …` for a credential, switch or secret only the owner can repair, otherwise
the failure and the job to rerun. Use **Re-run failed jobs**: a Package rerun reuses the
sealed package and never reserves a second number, and the stages do not run again. An
independent reporter files the incident issue for each job, as CI's reporter does. For an
owner action the incident is labelled `needs-owner` and its next step names the fix, such
as the secrets to set, or a push when the fix is in `.github/delivery.json`, since a rerun
reads the same commit.

## Move an app from ci.yml and testflight-deploy.yml

1. Wait until no `ci.yml` or `testflight-deploy.yml` run is queued or in progress.
2. In one pull request, add the [Common Workflow caller](../examples/common-workflow/.github/workflows/common-workflow.yml),
   split `verification` into stages and delete `ci.yml`. Two producers on the same push
   would run the UI tests twice and reserve two build numbers. Delete
   `testflight-deploy.yml` too, or keep it for manual branch deployments: remove its
   `workflow_run` trigger, the job `if:` that reads it and the `ci-workflow` input, and
   keep the name `TestFlight Deploy`.
3. Pin every mobile-delivery action and the Common Workflow to the same full SHA, then run
   `mobile-delivery callerChecks`. Keep `reconcile.yml`, `app-store-release.yml` and
   `app-store-rollout.yml`; they need no change.
4. Merge with `IOS_DELIVERY_ENABLED=false` first if you want to watch the stages, then set it
   to `true`. The next trunk push shows Commit stage, Acceptance stage, Package and Deploy
   internal in one run.

The preparation ledger is shared. Common Workflow packages are recorded under the caller workflow,
such as `.github/workflows/common-workflow.yml`, next to earlier `ci.yml` records, and are always
numbered `<count>.<attempt>` ([Build numbers](#build-numbers)). Remove `build_numbering`
from `.github/delivery.json` unless it says `commit_count`.
Reconcile deliveries repairs receipts and reports queued Common Workflow runs the same way.

## Validated on a real app

On 2026-12-09 Drippy ran the Common Workflow, then named the Pipeline, on three self-hosted Apple silicon Macs with runner
2.338.2, every job included, with `light-runner` set to the same labels:

- Each job ran on a self-hosted runner, rendered under the names above and checked out
  this repository at the called commit. The run's `path` was the caller's
  `.github/workflows/common-workflow.yml`. No job met a 403 with the caller permissions above.
- A signed-off commit passed its Commit stage on the signoff check in seconds, both as a
  Model A fast-forward and as a Model B pull request that auto-merged with rebase. An
  unsigned push, a pull request updated by rebase and the rebased commits a Model B merge
  lands on `main` ran the full Commit stage.
- Pushes that arrived while one Acceptance stage ran replaced each other's pending run.
  A Candidate whose commit was no longer the tip when its Package ran was reported as
  `Skipped: superseded`, and only the newer commit went on to Package.
- With the repository copies deleted, Package read every credential from `ios-delivery`.
  GitHub refused a job naming the environment from another branch before it reached a
  runner. Package named an entry that was not base64 as an owner action before it read
  anything, and the reporter filed the incident for `Pipeline / Package`.
- Package and Reconcile deliveries queued behind each other on `ios-delivery`, in both orders.
  **Re-run failed jobs** reran only Package and its reporter; GitHub listed the carried-over
  stage jobs under the new attempt, and the candidate proof accepts that record.
- The test gate stopped a Commit stage whose emulator suites were skipped, and the headline
  said how many tests were skipped.

Not yet seen on a real run: a signed package, its upload by Deploy internal and the
reporter for Deploy internal. A UI test that hangs in teardown holds the Acceptance runner
until `acceptance-timeout-minutes`, 180 by default; the job then ends cancelled without
naming the test, so set the timeout near the suite's real duration.

## Not yet in the Common Workflow

- **Stage failure incidents.** Package and Deploy internal file incident issues. A red
  Commit or Acceptance stage on the integration branch shows in the run and its summary but
  opens no incident, unlike `ci.yml`'s reporter.
- **AI review severity routing (decided).** A P1 finding means revenue impact: it files a
  `testflight-hold` issue that blocks promotion, not the merge. P2 to P4 findings become
  ordinary tickets. Hosted review today files every finding as an issue that holds nothing.
