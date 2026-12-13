# Versions and upgrades

## Versions

mobile-delivery follows [Semantic Versioning](https://semver.org). A breaking change to a caller,
an input, an operation or the configuration bumps the major version. The
[Changelog](changelog.md) lists every change, with the breaking ones first.

| Release | Date | Notes |
| --- | --- | --- |
| 2.0.0 | Not yet released | The Common Workflow, quarantine, and `maintenance` renamed to Reconcile deliveries |
| 1.2.0 | 2026-11-28 | Commit-count build numbers for the split workflows |
| 1.1.x | | Split workflows: `ci.yml` and `testflight-deploy.yml` |

Each release publishes the command-line zip and moves a major tag, such as `v2`. Pin the full
commit SHA, never the tag.

## Pinning

Every `uses:` line that names mobile-delivery, in every workflow of an app, names the same full
40-character commit SHA, followed by the version as a comment:

```yaml
uses: thinkfishhook/mobile-delivery/.github/workflows/common-workflow.yml@6d6208df0fcb28afb344b64c877510f8c5c97b79 # v2.0.0
```

- **One SHA everywhere.** `callerChecks` refuses a repository whose callers pin different commits.
- **A reachable commit.** Pin a release, or a `trunk` commit. A commit that only exists on a topic
  branch stops resolving when the branch is deleted, and every run then fails at startup.
- **The matching command line.** Use the release zip for the pinned commit on your Mac.

Let Dependabot propose upgrades, grouped so one pull request moves every pin; see
[Dependabot](integrate.md#dependabot).

## Upgrade an app

1. Read the Changelog entries between your pin and the new one, breaking changes first.
2. Update every pin to the new SHA, in one commit.
3. Make the configuration and caller changes the Changelog lists.
4. Run `mobile-delivery callerChecks` and `mobile-delivery validate` from the app checkout, with
   the new release's command line.
5. Land it like any other change. The first run on the delivery branch is the real test.

## Upgrade to 2.0.0

### Breaking: Reconcile deliveries

The `maintenance` action and its operations are renamed:

| 1.x | 2.0 |
| --- | --- |
| `thinkfishhook/mobile-delivery/maintenance` | `thinkfishhook/mobile-delivery/reconcile` |
| Operation `sweep` | Operation `reconcile` |
| `maintenance.yml` | `reconcile.yml`, named **Reconcile deliveries** |

The signing and App Store readiness checks can stay in `reconcile.yml`, or move to a separate
`check-signing.yml` as in the Common Workflow example. Copy the new
[reconcile.yml](https://github.com/thinkfishhook/mobile-delivery/blob/trunk/examples/common-workflow/.github/workflows/reconcile.yml)
and [check-signing.yml](https://github.com/thinkfishhook/mobile-delivery/blob/trunk/examples/common-workflow/.github/workflows/check-signing.yml).

### New and optional

- **The Common Workflow.** Moving to it is optional. See [Move from split workflows](migrate.md).
- **Quarantine and `xcodebuild_wrappers`.** See [Keep the test gate strict](quarantine.md).
- **Unattended `xcodebuild`.** Plugin and macro validation is skipped automatically. A stage that
  runs `xcodebuild` through a script should list it in `xcodebuild_wrappers`.

## Switch build numbering on the split workflows

The split workflows number builds with a three-part reservation sequence unless
`"build_numbering": "commit_count"` is set. Before turning it on, update every pin to 1.2.0 or
newer and let running and queued jobs on older pins finish.

To switch back, remove the setting. New reservations return to the three-part sequence. Keep every
pin on 1.2.0 or newer so the workflows can still read existing commit-count packages and receipts.

## Upgrading from before 1.1

Older all-in-one callers use the `testflight` action. Before the first schema-2 reservation
exists, you can restore the previous callers and pins together. After that, keep readers that
understand schema 2: 1.0.2 and earlier cannot read that state safely. Preserve preparation refs,
receipts and retained packages throughout, and let accepted uploads finish their recovery before
changing a caller's shape.

If an older maintenance run already wrote a receipt without preparation metadata, upgrade to a
release with commit-count receipt recovery. It keeps the tag when the earlier receipt matches a
sealed, verified reservation and the Apple record: tag target, receipt commit, marketing version,
build number, Apple build ID and, for App Store receipts, the App Store version ID. Investigate any
mismatch before retrying.
