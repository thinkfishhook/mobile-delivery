# mobile-delivery

**Trunk-based continuous delivery for native iOS apps, through one shared GitHub Actions
workflow.**

Each push to your delivery branch goes through named stages: Signoff, the Commit stage,
the Acceptance stage, Package and Deploy internal. The newest commit that passes every
stage reaches TestFlight internal testing, numbered by its place in history and recorded
by a tag. A scheduled workflow reconciles TestFlight with those records. A weekly workflow
can promote the newest eligible build to the App Store.

```mermaid
flowchart LR
  change([Change]) --> signoff[Signoff]
  signoff --> commit[Commit stage]
  commit -->|delivery branch only| acceptance[Acceptance stage]
  acceptance --> package[Package]
  package --> deploy[Deploy internal]
  deploy --> testflight([TestFlight internal])
  testflight -.->|weekly, when enabled| appstore([App Store])
```

mobile-delivery is built by [Fish Hook, LLC](https://fishhook.com), one developer with
about eight apps, and it is opinionated on purpose. Every app delivers the same way, and
one pin bump upgrades them all.

## Start here

<div class="grid cards" markdown>

- **New to the project?** Read [Why mobile-delivery](why.md), then
  [How a change ships](how-it-works.md).
- **Setting up an app?** Follow [Adopt the Common Workflow](adopt.md).
- **Managing signing?** See [who owns provisioning profiles](provisioning.md).
- **Something is red?** See [When something is red](when-red.md).
- **Looking up a word?** Every message uses the [Glossary](glossary.md)'s terms.

</div>

## What you get

- **One red box per gate.** Each stage is its own job and check, so a failure on your
  phone names the gate and leads with one line: what failed, and what to do.
- **Fast integration, thorough promotion.** Lint and unit tests gate the merge. UI tests
  run once, on the newest commit of the delivery branch, and gate delivery.
- **Local CI.** [Sign off](integrate.md#sign-off) a commit on your Mac and its Commit
  stage passes in Actions in seconds.
- **Build once.** Package signs each Candidate exactly once. TestFlight receives that sealed
  file, and a rerun never builds a second copy.
- **Numbers you can read.** Build `1686.1` is the first package of the commit with 1,686
  commits in its history.
- **Records that heal.** Receipt tags record each delivery. Reconcile deliveries repairs a
  missing record and opens an issue only for what it can't fix.
- **Secrets where they belong.** Signing credentials live in one environment, limited to the
  delivery branch, and reach only the two jobs that sign and upload.

## Status

This site describes `trunk`. The next release is **2.0.0**, which renames `maintenance`
to [Reconcile deliveries](records.md#reconcile-deliveries); see
[Versions and upgrades](upgrade.md). mobile-delivery delivers CordKeeper and Drippy for
iOS today. Google Play delivery is not built yet.
