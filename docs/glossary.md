# Glossary

Every message, issue and log line from mobile-delivery uses these words, and means only
this by them. If a message uses a word that is not here, or uses one differently, that is a
bug. [Roadmap and open questions](roadmap.md#vocabulary-the-code-still-gets-wrong) lists the
known ones.

## Workflows

| Term | Meaning |
| --- | --- |
| Common Workflow | The reusable GitHub Actions workflow every app calls from mobile-delivery (`.github/workflows/common-workflow.yml`), pinned to one commit SHA. It runs Signoff, the Commit stage, the Acceptance stage, Package and Deploy internal as separate jobs in the app's own repository, on the app's runners, with its secrets. Its checks read `Common Workflow / <job>`. Formerly called the Pipeline. |
| Split workflows | The older setup the Common Workflow replaces: an app's own `ci.yml`, which verifies and packages in one job, and `testflight-deploy.yml`, which uploads afterwards. Both call mobile-delivery actions step by step. Still supported. |
| Caller | The workflow file in an app's repository that calls the Common Workflow or a mobile-delivery action. |
| Pin | The full 40-character commit SHA a caller uses for every mobile-delivery workflow and action, such as `@6d6208df…`, usually followed by the version as a comment. |
| Watch companion | A watchOS app embedded in the phone app. Declare it as `watch_app` and any extensions inside it as `watch_extension` in [embedded targets](build-files-and-extensions.md#sign-a-watch-companion). |
| Reconcile deliveries | The scheduled workflow (`reconcile.yml`) that compares TestFlight with the receipts and the ledger, writes missing receipts, and opens or closes issues. Its `audit` operation also checks that every receipt points at the right commit. Formerly called maintenance, with a `sweep` operation. |
| Check signing | The dispatch-only workflow (`check-signing.yml`) that verifies the certificate and profiles without building (`verify-signing`), or checks App Store readiness (`app-store-preflight`). |
| Profile discovery | [Read-only selection](provisioning.md) of an active manual App Store profile for each bundle and distribution certificate. The product team manages those profiles in Apple Developer. |
| App Store release | The scheduled workflow that submits the newest eligible build for App Review and releases it. |
| App Store rollout | The dispatch-only workflow that pauses, resumes or completes a phased release. |

## Branches and commits

| Term | Meaning |
| --- | --- |
| Delivery branch | The one branch that delivers, such as `main` or `trunk`. Set by the caller's `branch` input. Also called the integration branch. |
| Change | A commit or pull request proposing new source for the delivery branch. |
| Commit number | How many commits a commit has in its history: `git rev-list --count <sha>`. Build numbers start with it. |
| Signoff | A successful `signoff` commit status saying the Commit stage passed on your Mac for that exact commit. Also the first Common Workflow job, which looks for that status. Compatible with [gh-signoff](https://github.com/basecamp/gh-signoff). |
| Model A | Landing a change by pushing a signed-off commit straight to the delivery branch. |
| Model B | Landing a change through a short-lived pull request that rebase-merges itself when its checks pass. |
| Superseded | A commit that is no longer the newest on the delivery branch. Its Package and Deploy internal are skipped, never failed, and the newer commit delivers instead. |

## Stages and tests

| Term | Meaning |
| --- | --- |
| Stage | A named gate a commit must pass, run as its own job. |
| Commit stage | Fast checks (lint, compile, unit tests) that must pass before a change lands. |
| Acceptance stage | Slow checks (UI and integration tests) on the newest commit of the delivery branch. They decide whether a commit may be delivered. |
| Newest wins | The Acceptance stage's concurrency: one running and one pending run per branch. A newer push replaces the pending run; the running run finishes. |
| Test gate | The rule that a stage passes only if its test reports show at least one test and no failures, errors or skips. |
| Quarantine | Tests a stage leaves out, each with a reason, listed under the stage's `quarantine` in `.github/delivery.json`. The headline counts them. |
| Wrapper | A script or tool that runs `xcodebuild` itself and passes its extra arguments on. A stage lists its wrappers in `xcodebuild_wrappers`. |
| Candidate | A commit that passed every stage and is still the newest on the delivery branch. Only a Candidate is packaged. |
| Candidate proof | Package's check, through the Actions API, that both stages succeeded on this exact commit with the same configuration digest. |
| Configuration digest | A hash of the delivery configuration a stage ran with, so Package can prove it builds from the same one. |
| Runner | A Mac (or Linux machine) that runs jobs. Fish Hook runs every job on its own self-hosted Macs. |
| Light runner | The runner for jobs that run no app checks: Signoff, a signed-off Commit stage and the reporters. |
| Evidence | Logs, test reports, `result.json` and `run-summary.json` a job keeps, under `build/pipeline/<stage>` and `build/delivery`. |

## Building and delivering

| Term | Meaning |
| --- | --- |
| Package | The Common Workflow job that builds and signs the Candidate once. Also the signed IPA it produces. |
| Build number | `<commit number>.<attempt>`, such as `590.1`. The split workflows may instead use a three-part reservation sequence, such as `198.1.4`. |
| Attempt | How many Common Workflow runs have packaged this commit. A new run of the same commit takes the next attempt; **Re-run failed jobs** keeps the same one. |
| Marketing version | The version users see, `YY.MM.RR`: year, month and that month's release, such as `26.12.01`. |
| Reserve | Package claiming a build number in the ledger before it builds, so two runs can never use the same number. |
| Ledger | The `mobile-delivery-state` branch of the app's repository, where reservations are written. Also called the state branch. |
| Seal | Package recording the finished IPA's checksum with its reservation, so Deploy internal uploads exactly that file. |
| Deploy internal | The Common Workflow job that uploads the sealed package to TestFlight internal testing. |
| Receipt | A git tag recording a delivery and pointing at the commit the build came from: `deploy/testflight/<version>/<build>` after a TestFlight upload, `submit/appstore/<version>/<build>` after an App Store submission and `deploy/appstore/<version>/<build>` after an App Store release. |
| Baseline | The commit set as `baseline` in `.github/delivery.json`. Builds whose commit number is below it are not tracked, so builds from before mobile-delivery raise no issues. |

## Audiences and promotion

| Term | Meaning |
| --- | --- |
| Audience | Who can install a package: the TestFlight internal group, then the App Store. |
| Promotion | Moving a Candidate's package to a wider audience, such as submitting it to the App Store. |
| Hold | An open `testflight-hold` issue that blocks a build from promotion. It closes with a commit that says `Fixes #<number>`. Automation can add a hold, but never lift one. |
| Rollout | Gradual release to the App Store: a phased release you can pause, resume or release to everyone. |
| Internal only | A build exported with `testflight_internal_only`, which Apple restricts to internal testers. It can never be promoted. |

## Switches and credentials

| Term | Meaning |
| --- | --- |
| Delivery switch | The repository variable `IOS_DELIVERY_ENABLED`, exactly `true` or `false`. Off skips Package and Deploy internal. |
| App Store switch | The repository variable `IOS_APPSTORE_ENABLED`, exactly `true` or `false`. Off stops scheduled App Store submissions. |
| `ios-delivery` | The GitHub environment that holds every delivery credential, limited to the delivery branch. Also the name of the queue that Package, Deploy internal, Reconcile deliveries and App Store release share, so they never run at the same time. |
| Owner action | Something only you can do, such as replacing a secret or a profile. A failure that needs one leads with `Owner action:`, and its issue carries the `needs-owner` label. |

## Records and issues

| Term | Meaning |
| --- | --- |
| Issue | A GitHub issue labelled `ios-delivery` that mobile-delivery opened. It says what's wrong, whether it matters, what to do and how it closes, and it closes itself when the problem is gone. |
| Waiting | An open issue whose problem Reconcile deliveries no longer finds, but can't yet confirm is settled. It says what will close it. |
| Settled | Confirmed resolved: the build has its receipt, is below the baseline, or is no longer a valid build in TestFlight. Only a settled problem closes its issue. |
| Red streak | An issue the split workflows' CI reporter opens when the delivery branch keeps failing, naming the commits suspected of causing it. The Common Workflow closes one on delivery, but doesn't open one. |
| Runner problem | A failure caused by the Mac rather than the change, such as a simulator that could not launch or a full disk. Its headline starts `Runner <name> needs attention`. |
