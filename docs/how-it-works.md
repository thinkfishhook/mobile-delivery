# How a change ships

This page follows one change from your Mac to TestFlight, then to the App Store. Each
term in bold is defined in the [Glossary](glossary.md).

```mermaid
flowchart TB
  subgraph mac[Your Mac]
    edit[Commit a change] --> so[mobile-delivery signoff]
  end
  subgraph gh[GitHub Actions, the app's own runners]
    s[Signoff] --> c[Commit stage]
    c -->|push to the delivery branch| a[Acceptance stage]
    a --> p[Package]
    p --> d[Deploy internal]
  end
  so -->|push or pull request| s
  d --> tf([TestFlight internal group])
  d --> r[(Receipt tag)]
  rec[Reconcile deliveries, hourly] -.compares.-> tf
  rec -.compares.-> r
  rel[App Store release, weekly] -->|newest eligible build| as([App Store])
```

## 1. Sign off on your Mac

You commit a change and run `mobile-delivery signoff`. It runs the **Commit stage** on a
clean snapshot of that exact commit, using the Xcode your app pins. If it passes, it posts
a successful `signoff` status on the commit. This is local CI: your Mac has already done
the work, so Actions doesn't do it again.

Signing off is optional. Without it the Commit stage simply runs in Actions.

## 2. Integrate

You land the change in one of two ways:

- **Push it** to the delivery branch.
- **Open a pull request** that rebase-merges itself once its checks pass.

Either event starts the app's **Common Workflow** run.

## 3. Signoff and the Commit stage

The first job, **Signoff**, looks for a successful `signoff` status on the commit. If there
is one, the **Commit stage** passes on a light runner in seconds. If there isn't (a
Dependabot update, a GitHub rebase, a push that skipped hooks), the Commit stage runs your
lint, build and unit-test commands on your runner.

Every stage passes the **test gate**: its reports must show at least one test and no
failures, errors or skips. A pull request stops here. Its checks gate the merge.

## 4. The Acceptance stage

On the delivery branch, the **Acceptance stage** runs the slow tests: UI tests and
integration tests. Only the newest commit matters. While one Acceptance run is going, a
newer push waits as the pending run, and an even newer push replaces it. A running
Acceptance stage is never cancelled.

A commit that passes both stages is a **Candidate**.

## 5. Package

**Package** first proves, through the Actions API, that both stages passed on this exact
commit with the same configuration. It then checks that the commit is still the branch tip.
A commit that a newer push has overtaken is **superseded**: Package reports
`skipped: superseded`, and the newer commit delivers instead.

For the tip, Package checks that every credential is present, then **reserves** a build
number in the **ledger**: `<commit count>.<attempt>`, such as `1686.1`. It archives and signs
the app with the distribution identity from the `ios-delivery` environment, and **seals**
the IPA by recording its checksum with the reservation.

## 6. Deploy internal

**Deploy internal** checks once more that the commit is still the tip, uploads exactly the
sealed IPA to App Store Connect, and adds it to your internal TestFlight group. It then
writes a **receipt**: the tag `deploy/testflight/<version>/<build>`, pointing at the
commit. Testers can install the build as soon as Apple finishes processing it.

If Package or Deploy internal fails, a reporter job opens an **issue** saying what's wrong
and what to do. **Re-run failed jobs** reuses the sealed package and the reserved number.

## 7. Reconcile

Every hour, **Reconcile deliveries** compares TestFlight with the receipts and the ledger.
It writes a receipt that a failed upload step missed, and opens an issue for anything it
can't repair, such as a TestFlight build with no delivery record. An issue closes itself
once its problem is confirmed settled.

## 8. Release to the App Store

When you turn the App Store switch on, the **App Store release** workflow runs weekly. It
submits the newest eligible TestFlight build for review and releases it, by default as a
phased rollout. An open **hold** issue blocks a build from promotion until a commit that
`Fixes` the hold is delivered. The **App Store rollout** workflow pauses, resumes or
completes a phased release.

## What runs where

| Job | Pull request | Delivery branch push | Runner | Secrets |
| --- | --- | --- | --- | --- |
| Signoff | Yes | Yes | `light-runner` | None |
| Commit stage | Yes | Yes | `light-runner` if signed off, otherwise `runner` | None |
| Acceptance stage | No | Yes | `acceptance-runner` or `runner` | None |
| Package | No | Yes, when delivery is on | `package-runner` or `runner` | `ios-delivery` |
| Deploy internal | No | Yes, after a packaged Candidate | `package-runner` or `runner` | `ios-delivery` |

The [Common Workflow reference](common-workflow.md) lists every input, permission and
timeout.
