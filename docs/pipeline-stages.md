# Pipeline stages

A change becomes a release through named stages. Each stage is a job, and the job name is
the stage name, so a red box says which gate stopped the commit.

| Stage | Runs | Gates | Target |
| --- | --- | --- | --- |
| Commit stage | Format, lint, static analysis, compile, unit tests | Integration | Under about 10 minutes |
| Acceptance stage | UI and integration tests on the integration tip | Promotion | Newest tip wins |

The Commit stage gates the merge or push. Slow UI tests never block integration; they
decide whether the commit is a Candidate that may be promoted.

## Vocabulary

| Term | Meaning | Apple today | Google Play (future adapter) |
| --- | --- | --- | --- |
| Change | A commit or pull request proposing new source | Same | Same |
| Signoff | A successful `signoff` commit status recording that the Commit stage passed locally on that exact commit | Same | Same |
| Commit stage | Fast checks that gate integration | Same | Same |
| Acceptance stage | Slow checks on the integration tip that gate promotion | Same | Same |
| Package | One signed, sealed build of a verified commit | IPA artifact from `ci.yml` | AAB |
| Candidate | A commit that passed every stage and may be promoted | — | — |
| Audience | Who can install a package | TestFlight internal group, then App Store | Internal, closed, open testing, production tracks |
| Promotion | Moving a Candidate's package to a wider Audience | App Store submission | Track promotion |
| Hold | An open issue that blocks promotion of a package | `testflight-hold` issue | Same issue, applied to track promotion |
| Rollout | Gradual release to the widest Audience | Phased release: pause, resume, release to all | Staged rollout percentage, halt, resume |
| Receipt | A tag recording what was delivered | `deploy/testflight/…`, `submit/appstore/…`, `deploy/appstore/…` | Equivalent tags |

## Configure the stages

Split `verification` in `.github/delivery.json` into stages. Each stage has `commands`,
`test_reports` and optional `evidence`, with the same rules as the flat list. Give each
stage its own report paths. See the [pipeline example](../examples/pipeline/.github/delivery.json).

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

## Run a stage

The same engine command runs on a Mac and in Actions. Flags work locally; the composites
pass the same options through environment variables.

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

## Signoff is local CI

`mobile-delivery signoff` refuses a commit GitHub does not have yet, runs the Commit stage
on it, and posts a successful `signoff` status on that SHA. The context matches
[gh-signoff](https://github.com/basecamp/gh-signoff), so either tool counts. A rebase
creates new commits, which have no signoff until you run it again.

In Actions the Commit stage follows one rule: a commit with a successful `signoff` status
passes on `ubuntu-latest` in seconds; any other commit, such as a Dependabot update, a push
that skipped hooks or a GitHub rebase, runs the Commit stage on the configured runner.

Sign off before the event that runs the Pipeline. Pushing a topic branch with no open pull
request does not run it. Two models coexist, chosen per change:

- **Model A, direct push.** Push the commit to a topic branch, run `signoff`, then
  fast-forward the integration branch to that commit.
- **Model B, pull request.** Push the topic branch, run `signoff`, then open the pull
  request. For a later update to an open pull request, the Commit stage may start before
  your signoff; let it run, or re-run the workflow after signing off.

Commits from forks never run on app runners. A maintainer can review one and sign it off.

## Call the shared Pipeline

Apps call the shared workflow with one pinned line. Upgrading every app is one pin bump,
grouped with the other mobile-delivery actions by Dependabot. See the
[example caller](../examples/pipeline/.github/workflows/pipeline.yml).

```yaml
jobs:
  pipeline:
    name: Pipeline
    permissions: { contents: read, statuses: read }
    uses: thinkfishhook/mobile-delivery/.github/workflows/pipeline.yml@FULL_RELEASE_SHA
    with:
      branch: main
      runner: '"macos-26"'
```

`runner` and the optional `acceptance-runner` are JSON `runs-on` values. The jobs render as
`Pipeline / Signoff`, `Pipeline / Commit stage` and `Pipeline / Acceptance stage`. Require
`Pipeline / Commit stage` for merges. The shared jobs check out this repository at the
called commit with `job.workflow_sha`, which needs runner v2.334.0 or newer. The Pipeline
takes no secrets, so apps that declare `build_environment` values keep their existing
verification workflows for now.

The Acceptance stage runs only for pushes to `branch`, after the Commit stage passes. Its
concurrency is newest wins: one run and one pending run per branch, and a newer push
replaces the pending one. Jobs that reserve builds or write receipts keep the strictly
serialized `ios-delivery` queue.

## Not yet in the Pipeline

- **Package and deployment jobs.** `ci.yml` still verifies every stage before it packages,
  and `testflight-deploy.yml` still deploys that package. Keep both while adopting the
  Pipeline for pull requests and stage visibility.
- **AI review severity routing (decided).** A P1 finding means revenue impact: it files a
  `testflight-hold` issue that blocks promotion, not the merge. P2 to P4 findings become
  ordinary tickets. Hosted review today files every finding as an issue that holds nothing.
