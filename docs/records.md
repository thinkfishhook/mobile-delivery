# Builds, receipts and records

mobile-delivery keeps four kinds of record: version numbers inside each build, reservations in
the ledger, receipt tags on each delivered commit, and issues for problems that need attention.
Together they answer one question at any time: which commit is in which build, and where did that
build go?

## Marketing versions

Every build's version is `YY.MM.RR`: the year and month in the app's `timezone`, then that
month's release number, such as `26.12.01`.

New builds use the current month's version one past the highest version of that month that
Apple already has submitted or shipped. Each App Store submission closes its version: the next
build that month becomes `26.12.02`. A new month starts again at `01`. Don't commit version bumps
to `MARKETING_VERSION`, `CURRENT_PROJECT_VERSION`, `CFBundleShortVersionString` or
`CFBundleVersion`. Package sets them at archive time.

## Build numbers

| Form | Example | Used by |
| --- | --- | --- |
| `<commit count>.<attempt>` | `1686.1` | The Common Workflow always; the split workflows with `"build_numbering": "commit_count"` |
| `<a>.<b>.<c>` reservation sequence | `198.1.4` | The split workflows by default |

- **Commit count** is `git rev-list --count` of the built commit: how many commits its history
  holds. It is between 1 and 9,999.
- **Attempt** counts packagings of that commit, from 1 to 99. **Re-run failed jobs** keeps the
  attempt; a new run of the same commit takes the next one.

So `1686.1` says: the first package of the commit with 1,686 commits in its history. Find it with
`git log` on the delivery branch, or from its receipt tag.

Three-part numbers sort below commit-count numbers, so an app can move from one to the other
without a new marketing version. The other way round, Package refuses to build a commit whose
number would sort below a build of the same version that already exists.

## The ledger

Package reserves each build number before it builds, by writing it to `reservations.json` on
the app's `mobile-delivery-state` branch. Writes use compare-and-swap, so two runs can never
reserve the same number. When the IPA is finished, Package **seals** it by recording its checksum
with the reservation, and Deploy internal uploads only a file with that checksum.

Leave the `mobile-delivery-state` branch alone: don't delete it, protect it with rules the
workflows can't satisfy, or edit it by hand. Retiring it is on the
[roadmap](roadmap.md#open-questions).

## Receipts

A receipt is a git tag that points at the commit a build came from:

| Tag | Written by | When |
| --- | --- | --- |
| `deploy/testflight/<version>/<build>` | Deploy internal, or Reconcile deliveries as a repair | The build is in TestFlight |
| `submit/appstore/<version>/<build>` | App Store release | The build was submitted for App Review |
| `deploy/appstore/<version>/<build>` | Reconcile deliveries | Apple released the version |

Receipts are immutable. Never move or delete one, and don't create tags under `deploy/` or
`submit/` yourself: Reconcile deliveries reports a tag it didn't write, with the command to
delete it.

The `IOS_RECEIPT_TOKEN` writes them. It needs **Contents** and **Workflows** write access, because
GitHub refuses a tag on a commit that changes workflow files without Workflows access.

## Reconcile deliveries

The scheduled `reconcile.yml` workflow (hourly in the example) compares three sources: what App
Store Connect has, the receipts, and the ledger.

| Operation | Does |
| --- | --- |
| `reconcile` | Writes missing receipts it can prove, opens issues for what it can't fix, and closes issues whose problems are settled. The scheduled default. |
| `audit` | Also checks that every existing receipt points at the right commit. |

It holds the `ios-delivery` queue, so it never runs alongside a Package or Deploy internal job.
Its summary lists each recent delivery, such as
`internal/814cc36c…: delivered; appstore/26.11.01: released to all users`.

The **baseline** in `.github/delivery.json` bounds the search: builds whose commit count is below
it are not tracked, so builds from before mobile-delivery raise no issues.

## Issues

Issues are how mobile-delivery asks for attention. Each carries the `ios-delivery` label and a
hidden marker, `<!-- mobile-delivery:… -->` by default (see `incident_marker`), so it can be found
and updated instead of duplicated.

| Opened by | When |
| --- | --- |
| Report Package, Report Deploy internal | The job failed |
| Reconcile deliveries | A record it can't repair, such as a TestFlight build with no delivery record, or a receipt it didn't write |
| The split workflows' CI reporter | The delivery branch keeps failing (a red streak) |

### Shape

Every issue reads **What's wrong**, **Does it matter?**, **What to do** and **How this closes**,
under a plain title such as *TestFlight build 26.12.01 (198.1) has no delivery record*. Technical
details sit in a collapsed section.

### Labels

| Label | Meaning |
| --- | --- |
| `ios-delivery` | Opened by mobile-delivery |
| `needs-owner` | Only you can fix it, such as a secret or a profile |
| `testflight-hold` | A [hold](app-store.md#hold-a-build) that blocks promotion. Only the commit that fixes it, or a person, can lift one. |

### Closing

An issue closes only when its problem is confirmed **settled**. For a TestFlight build, settled
means one of:

- the build has its receipt;
- the build is below the baseline;
- App Store Connect no longer has a valid, unexpired copy of it.

An issue whose problem is no longer detected, but not yet confirmed settled, shows
`State: WAITING` and says what will close it. Silence, such as an App Store read that failed,
never closes an issue.

## Evidence

New signed packages record `profile_uuids` in `manifest.json`. The keys are bundle IDs and
the values identify the exact provisioning profiles used. Older packages can omit the field.
See [Provisioning profiles](provisioning.md) for the selection rules.

| Where | What | Kept |
| --- | --- | --- |
| `build/pipeline/<stage>` | A stage's logs, test reports, `result.json` | 90 days, as a run artifact |
| `build/delivery` | `run-summary.json`, the structured result agents read | With the job's artifact |
| The sealed package | The IPA, symbols and manifest | 14 days |
