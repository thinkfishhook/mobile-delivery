# When something is red

Every failure is meant to be understood from your phone. This page explains what a red box
means and what to do about it.

## Read the red box

The failed job's name is the gate that stopped the commit, and its first annotation is a
one-line headline:

| Red box | It means | What it blocks |
| --- | --- | --- |
| `Common Workflow / Commit stage` | A lint, build or unit-test command failed, or the test gate refused a report | The merge (on a pull request), and delivery of this commit |
| `Common Workflow / Acceptance stage` | A UI or integration test failed | Delivery of this commit |
| `Common Workflow / Package` | Building, signing or proving the Candidate failed | Delivery of this commit |
| `Common Workflow / Deploy internal` | Upload, TestFlight assignment or the receipt failed | This build reaching testers |

The stage jobs also write a job summary, with **What this blocks**, the failing tests or
command, and where the evidence is. For deeper digging, each job keeps its logs, test reports,
`result.json` and `run-summary.json` as an artifact. Hand those to an agent; you shouldn't
have to read a raw log to know what happened.

## The kinds of failure

### Your change broke something

The headline names the failing tests or the failing command. Fix forward: push a commit that
fixes it. The next push runs again, and the newest commit that passes delivers.

A commit that fails its Acceptance stage is never delivered, but the branch keeps moving.
There's nothing to roll back.

### Owner action

A headline that starts with `Owner action:` is something only you can fix, such as:

- a missing or empty secret in `ios-delivery`;
- [profile discovery](provisioning.md#resolve-an-owner-action) found no unique match, or a profile lacks a capability the app now uses.
- a delivery switch that isn't exactly `true` or `false`;
- a setting in `.github/delivery.json` that contradicts the Common Workflow.

The headline names what to change, never a secret's value:

```text
✗ Package: `ios-delivery` environment is missing `ASC_KEY_ID` and `IOS_EMBEDDED_PROFILES` entry `com.example.app.Widget`.
```

Fix it, then **Re-run failed jobs**. The stages don't run again. If the fix is in
`.github/delivery.json`, push it instead, since a rerun reads the same commit.

### A runner problem

Some failures are the Mac's, not the change's:

- a simulator that couldn't launch the test runner, so no tests ran;
- a full disk.

The headline then reads `Runner <name> needs attention: <cause> (<n> GB free)`. Re-run the job
once. If it fails the same way, fix the runner; see [Run the runners](runners.md). Runner
problems never open a red-streak issue.

### Superseded

`skipped: superseded` on Package isn't a failure. A newer commit reached the branch tip, and
that commit delivers instead.

### Cancelled

An Acceptance stage shown as cancelled was a pending run that a newer push replaced. Its
Package and Deploy internal are skipped. A run that hit its timeout also shows as cancelled;
see [Hung tests](quarantine.md#hung-tests).

## Re-run failed jobs

**Re-run failed jobs** reruns only what failed, plus the jobs after it:

- A Package rerun reuses the sealed package and its build number. It never reserves a second
  number.
- A Deploy internal rerun uploads the same sealed file, or finds that Apple already has it and
  finishes the receipt.

A new Common Workflow run of the same commit, for example after the branch was moved back to
it, packages again and takes the next attempt, such as `536.2`.

## Issues

When Package or Deploy internal fails, a reporter job opens or updates a GitHub issue labelled
`ios-delivery`. Reconcile deliveries opens issues for records it can't repair, such as a
TestFlight build with no receipt. Every issue reads:

- **What's wrong**, in one sentence;
- **Does it matter?**, and to whom;
- **What to do**, as a concrete next step;
- **How this closes.**

Technical details sit in a collapsed section. An issue that needs you carries the
`needs-owner` label.

Issues close themselves. An issue whose problem is no longer detected, but not yet confirmed
settled, shows **Waiting** and says what will close it. Silence, such as an App Store read
that failed, never closes an issue.

## Undo a build

Mobile has no rollback. To take back a change, `git revert` it. The revert is a new commit, so
it gets a new, higher build number and delivers like any other.

Re-delivering an older commit is refused when a newer build of the same version already
reached TestFlight, because its number would sort lower than the build people have.

To stop a bad build reaching the App Store, file a hold; see
[Release to the App Store](app-store.md#hold-a-build).

## A red delivery branch

A failed Commit or Acceptance stage on the delivery branch shows in the run and its summary,
but doesn't open an issue. The split workflows' CI reporter does open one, a red-streak issue.
Whether the Common Workflow should is an
[open question](roadmap.md#open-questions).
