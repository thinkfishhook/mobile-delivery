# Glossary

Every message, issue and log line from mobile-delivery uses these words and means only
this by them. If a message uses a word that is not here, that is a bug.

## Stages and commits

| Term | Meaning |
| --- | --- |
| Common Workflow | The GitHub Actions workflow every app calls from mobile-delivery (`.github/workflows/common-workflow.yml`), pinned to one SHA. It runs Signoff, the Commit stage, the Acceptance stage, Package and Deploy internal as separate jobs in the app's own repository, on the app's runners, with its secrets. Its checks read `Common Workflow / Commit stage`. |
| Split workflows | The older setup the Common Workflow replaces: an app's own `ci.yml`, which verifies and packages in one job, and `testflight-deploy.yml`, which uploads afterwards. Both call mobile-delivery actions step by step. |
| Delivery branch | The branch the Common Workflow delivers from, such as `main`. Set by the caller's `branch` input. |
| Commit number | How many commits a commit has in its history: `git rev-list --count <sha>`. Build numbers start with it. |
| Signoff | A `signoff` commit status saying the Commit stage passed on your Mac for that exact commit. A signed-off push skips the Commit stage in Actions. |
| Commit stage | Fast checks (lint, compile, unit tests) that must pass before a change lands. |
| Acceptance stage | Slow checks (UI and integration tests) on the newest commit of the delivery branch. |
| Test gate | The rule that a stage passes only if its test reports have at least one test and no failures, errors or skips. |
| Quarantine | Tests a stage leaves out, each with a reason, listed under the stage's `quarantine` in `.github/delivery.json`. The headline counts them. |
| Candidate | A commit that passed every stage and is still the newest on the delivery branch. Only a Candidate is packaged. |
| Superseded | A commit that is no longer the newest on the delivery branch. Its Package and Deploy internal are skipped, never failed, and the newer commit delivers instead. |

## Building and delivering

| Term | Meaning |
| --- | --- |
| Build number | `<commit number>.<attempt>`, such as `590.1`. |
| Attempt | How many Common Workflow runs have packaged this commit. A new run of the same commit takes the next attempt; **Re-run failed jobs** keeps the same one. |
| Reserve | Package claiming a build number in the ledger before it builds, so two runs can never use the same number. |
| Ledger | The `mobile-delivery-state` branch of the app's repository, where reservations are written. |
| Package | The Common Workflow job that builds and signs the Candidate once. Also the signed IPA it produces. |
| Seal | Package recording the finished IPA's checksum with its reservation, so Deploy internal uploads exactly that file. |
| Deploy internal | The Common Workflow job that uploads the sealed package to TestFlight internal testing. |
| Receipt | A git tag recording a delivery, such as `deploy/testflight/26.12.01/590.1`. It points at the commit the build came from. |

## Keeping records straight

| Term | Meaning |
| --- | --- |
| Reconcile deliveries | The scheduled workflow that compares TestFlight with the receipts and the ledger, writes missing receipts, and opens or closes issues. Its `audit` operation also checks that every receipt points at the right commit. |
| Baseline | The commit set as `baseline` in `.github/delivery.json`. Builds whose commit number is below it are not tracked, so builds from before the Common Workflow raise no issues. |
| Issue | A GitHub issue labelled `ios-delivery` that mobile-delivery opened. It says what's wrong, whether it matters, what to do and how it closes, and it closes itself when the problem is gone. |
| Waiting | An open issue that Reconcile deliveries no longer finds but cannot yet confirm is settled. It says what will close it. |
| Owner action | Something only you can do, such as replacing a secret or a profile. Its issue carries the `needs-owner` label. |
| Check signing | The diagnostic that verifies the certificate and profiles in `ios-delivery` without building. |
