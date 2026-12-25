# Decisions

Each record states a decision, why it was made, and what it replaced. When two records
disagree, the newer one wins and the older one says **Superseded**. Dates are 2026.

## Delivery model

### D1. Trunk-based development with two ways to land a change

*December 8. Active.*

A change lands on the delivery branch either by a direct push of a signed-off commit, or
through a short-lived pull request that rebase-merges itself once its checks pass. You
choose per change. Typically you open a pull request when you want an AI review.

**Why:** trunk must always be releasable, integration should be quick, and pull requests
should not become a gate that forces a switch from producing to reviewing.

### D2. Fast checks gate integration; slow checks gate promotion

*December 8. Active.*

The Commit stage (lint, compile, unit tests, aiming for under about ten minutes) must
pass before a change lands. The Acceptance stage (UI and integration tests) runs only on
the delivery branch, and decides whether a commit may be packaged.

**Why:** a dozen evening changes, each with about two hours of UI tests, will not fit
overnight. Semantic conflicts only show on the integrated commit anyway.

**Consequence:** pull requests reach the delivery branch without UI tests. UI regressions
show up on the branch first.

### D3. Signoff is local CI

*December 8. Active.*

`mobile-delivery signoff` runs the Commit stage on your Mac, on a clean snapshot of the
exact commit, and posts a `signoff` commit status. A signed-off commit passes its Commit
stage in Actions in seconds. Any other commit (Dependabot, a push that skipped hooks, a
GitHub rebase) runs the Commit stage on the runners. The status is compatible with
[gh-signoff](https://github.com/basecamp/gh-signoff).

**Why:** the stage has already run on your Mac, so running it again wastes runner time.
A rebase makes new commits, which correctly need a new signoff.

### D4. One shared reusable workflow: the Common Workflow

*December 8; renamed December 12. Active.*

Apps call `.github/workflows/common-workflow.yml` from one pinned `uses:` line. It runs
Signoff, the Commit stage, the Acceptance stage, Package and Deploy internal as separate
jobs in the app's repository, on its runners, with its secrets.

**Why:** don't repeat yourself. Upgrading every app is one pin bump.

**Replaced:** the name "Pipeline" or "shared Pipeline". It was ambiguous about *what* is
shared. The split workflows (`ci.yml` plus `testflight-deploy.yml`) remain supported.

### D5. Three layers: workflow shape, composite mechanics, Kotlin decisions

*December 8. Active.*

The workflow YAML owns the job graph. Composite actions own the mechanics. The Kotlin
engine owns every decision. Its commands are named after the domain (`stage`, `signoff`,
`package`, `deploy`), and each option can also be given as an environment variable, so
the same command runs on a Mac and in Actions.

### D6. Package and Deploy internal are part of the Common Workflow

*December 8. Active.*

Package runs after both stages pass. It reserves a build number, archives, signs and
seals once. Deploy internal uploads that sealed file.

**Why:** the UI tests run once instead of twice, each commit has one run graph, you rerun
only the failed job, signing secrets reach only these two jobs, and only Candidates are
packaged.

### D7. A runtime Candidate proof

*December 8. Active.*

Before reserving anything, Package asks the Actions API whether both stages succeeded on
this exact commit, with the same configuration digest, in the newest attempt that ran
them. It doesn't rely on `needs:` alone.

**Why:** defense in depth against copied workflow files or manual invocation.

**Replaced:** the `verified-source.json` proof file.

## Concurrency

### D8. Newest wins in the Acceptance stage; a running run is never cancelled

*December 8, reaffirmed December 12. Active.*

Each delivery branch has at most one running and one pending Acceptance stage. A newer
push replaces the pending run, but never cancels the running one.

**Why:** with roughly 90-minute UI suites, cancelling on every push would mean nothing
ever finishes. A finished run is also evidence about its commit, and cancelled runs are
noise at 6:30 AM. To trade evidence for speed, cancel a run yourself with `gh run cancel`.

### D9. Only the branch tip is delivered

*December 8, reaffirmed December 13. Active.*

A Candidate that is no longer the delivery-branch tip when Package runs is reported as
`skipped: superseded`, and the newer commit delivers instead.

**Why:** you only install the newest TestFlight build. Under frequent pushes the tip
stays "pending" all day, and the last commit of the day delivers overnight.

A proposal to deliver any green commit newer than the last delivery was considered on
December 13 and declined.

## Builds and records

### D10. Build numbers are `<commit count>.<attempt>`

*December 10. Active.*

The commit count is `git rev-list --count` of the Candidate. The attempt counts Common
Workflow runs that packaged that commit. **Re-run failed jobs** reuses the sealed build.
No app option changes this.

**Replaced:** three-part sequence numbers such as `198.1.4`, which sort below the new
numbers.

**Consequence:** you can't roll back past a build that already reached TestFlight,
because its number would sort lower. Use `git revert`, which makes a new commit.

### D11. Receipts are tags

*Before December. Active.*

Each delivery writes a tag that points at the source commit:
`deploy/testflight/<version>/<build>`, `submit/appstore/…` and `deploy/appstore/…`.

### D12. The reservation ledger stays on a branch, for now

*Before December. Active, under review.*

Build-number reservations are written to `reservations.json` on the
`mobile-delivery-state` branch, with compare-and-swap. The owner dislikes this state
branch. Retiring it in favor of receipt tags or App Store Connect is deferred.

### D13. Reconcile deliveries, not "maintenance"

*December 11. Active. Breaking change.*

The scheduled workflow that compares TestFlight with the receipts and the ledger is
**Reconcile deliveries** (`reconcile.yml`), with operations `reconcile` and `audit`. The
signing and App Store readiness diagnostics moved to **Check signing**
(`check-signing.yml`).

**Replaced:** `maintenance` and its `sweep` operation. The name should say what the
workflow does: reconcile a ledger.

### D14. An issue closes only when settled

*December 11. Active.*

An issue closes only when its problem is confirmed settled. A problem that is no longer
detected but not yet confirmed shows as **Waiting**, and says what will close it. Silence,
such as a failed App Store read, never closes an issue.

### D15. One issue shape

*December 11. Active.*

Every issue mobile-delivery opens reads **What's wrong**, **Does it matter?**, **What to
do** and **How this closes**, under a plain title. Technical details sit in a collapsed
section.

**Why:** terse is good, but "Owner action required" with no next step is not.

## Tests

### D16. A strict test gate

*Before December. Active.*

A stage passes only if its reports show at least one test and no failures, errors or
skips. This catches a suite that quietly stopped running.

### D17. Quarantine with a reason

*December 11; narrowed December 12. Active.*

A stage's `quarantine` lists tests to leave out, each with a reason. The test doesn't run,
so the gate stays strict for every other test. The headline counts quarantined tests.
The arguments go only to `xcodebuild` commands and to scripts listed in
`xcodebuild_wrappers`. A quarantine that would reach no `xcodebuild` is refused.

**Replaced:** skipping a test in two places, with an `XCTSkip` in the test and a
`-skip-testing` argument in the command.

## Runners and Xcode

### D18. Every job runs on self-hosted runners

*December 8. Active.*

Fish Hook runs every job on its own Macs. The `light-runner` input moves the jobs that run
no app checks off GitHub-hosted runners too.

### D19. Runners never wait for approval

*December 12. Active.*

Package's archive, `xcodebuild` stage commands and declared wrappers always get
`-skipPackagePluginValidation -skipMacroValidation`. Otherwise every plugin update means
logging in to a Mac mini to click Trust. `Package.resolved` still pins exact versions.

### D20. The configured Xcode, found automatically

*December 12. Active.*

Local stages and signoff use the Xcode named in `.github/delivery.json`. If the default
Xcode differs, the engine finds a matching install under `/Applications`, and otherwise
says how to install one.

## Credentials

### D21. One environment for delivery credentials

*December 9. Active.*

Every delivery credential lives in the `ios-delivery` environment, which only the
delivery branch may use. Only Package and Deploy internal (and the dispatch workflows that
need Apple access) bind it. Each secret is passed by name, and each job checks that every
credential it needs is set before it reserves anything.

**Replaced:** the `credential-scope` input and repository secrets.

### D25. Read profiles from Apple

*December 25. Active.*

Product teams own their signing prerequisites. Fish Hook manages distribution identities and
API access. Apple is the source of truth for provisioning profiles. Mobile Delivery discovers
and validates one profile per bundle at signing time and records its UUID with the build.
Only the product team changes App IDs, capabilities and profiles. Discovery stops on ambiguity.

This replaces copying profiles into GitHub as the default. Renewing a profile used to require
a second update in GitHub. Combining a phone widget, Watch app and complication can also exceed
GitHub's per-secret size limit. Reading Apple's current profiles avoids both problems.
[Explicit profile inputs](provisioning.md#keep-explicit-profiles) remain available for teams
that need to select particular profiles or verify signing offline.

## Review

### D22. AI review advises; a hold blocks promotion

*December 8. Decided, not built.*

Vendor AI review is advisory: it is non-deterministic, so it makes a poor gate and a good
advisor. The intended routing: a finding with revenue impact (P1) files a
`testflight-hold` issue that blocks App Store promotion, not the merge. P2 to P4 findings
become ordinary issues.

**Replaced:** an early idea to let P1 findings block the merge. The bot pull request and
automatic finding-issue prototype is retired.

## Releases

### D23. Semantic versioning; v2.0.0 next

*December 12. Decided.*

mobile-delivery follows [SemVer](https://semver.org). Renaming `maintenance` to
`reconcile` breaks callers, so the next release is 2.0.0. Apps pin a full commit SHA, with
the version as a comment.

### D24. Pin only commits that stay reachable

*December 11. Active.*

Pin trunk or release commits, never a topic branch commit. A deleted branch made one
app's pin unreachable and stopped its runs.
