# Why mobile-delivery

mobile-delivery is how Fish Hook, LLC ships its native iOS apps. Fish Hook is one person
with about eight apps. Every app should deliver the same way, so that delivery is
something to think about once, in one place, with one vocabulary.

This page says what the project believes. The rest of the site follows from it.

## Continuous Delivery, sized for one person

The design follows Jez Humble and David Farley's *Continuous Delivery* and Nicole
Forsgren, Jez Humble and Gene Kim's *Accelerate*:

- **A deployment pipeline of named stages.** A fast Commit stage gates integration. A
  slow Acceptance stage gates promotion. Each stage is a job whose name is the stage
  name, so a red box says which gate stopped a commit.
- **Build once, promote that build.** Package builds and signs a commit exactly once.
  TestFlight, and later the App Store, receive that same sealed file.
- **Trunk is always releasable.** When something reaches users and is wrong, the fix
  goes forward in a new commit. Mobile has no rollback.

## Trunk-based development

Changes land on one delivery branch (`trunk` or `main`) in a straight line of
commits. There are no long-lived branches and no merge commits.

Two ways of landing a change coexist, chosen per change:

- **Push directly** after [signing off](integrate.md#sign-off) the commit on your Mac.
- **Open a short-lived pull request** when you want an AI review. It merges itself,
  rebased, once its checks pass.

Pull requests are a tool, not a ceremony. Requiring a person to approve every change
would be an artificial change approval board, so nothing waits for a human approval.

## Deploying is not releasing

Mobile has four clocks that run at different speeds:

| Step | What happens | Who controls the speed |
| --- | --- | --- |
| Integrate | A change lands on the delivery branch | You |
| Deploy | A build reaches TestFlight, then passes App Store review | Apple |
| Adopt | People update the app on their devices | Users |
| Release | A feature turns on, for example behind a flag | You |

mobile-delivery automates integrate and deploy. It records each one, so you always
know which commit is in which build and where that build went.

## Glanceable at 6:30 AM

Work happens in evening bursts, often a dozen changes. By morning everything should be
integrated, tested and on TestFlight, and the newest build is the only one worth
installing. Twelve changes do not need twelve TestFlight builds.

So every failure must be readable on a phone, from the GitHub notification, in one
glance:

- the red box names the stage;
- the first line says what failed and what it blocks;
- anything only you can fix starts with **Owner action** and says exactly what to do;
- the full logs and structured evidence are there for an agent to dig through.

Messages are short, and they never leave you wondering what you were supposed to do.

## Opinionated, not configurable

Every Fish Hook app delivers the same way. When an app does not fit, its workflow
fails with a clear error rather than offering a switch. Fewer options means one upgrade
path: changing one shared workflow upgrades every app.

Some examples of this stance:

- Builds are always numbered `<commit count>.<attempt>`.
- Delivery credentials always live in the `ios-delivery` environment.
- Every job runs on the app's own self-hosted Macs.
- Every shared workflow and action is pinned to one full commit SHA.

## Machines do machine work

A runner nobody is logged in to must never wait for a person. Xcode's plugin and macro
approval prompts are skipped there, and a runner that is out of disk space or can't
launch a simulator says so in the headline, so you know to fix the Mac, not the code.

AI review comes from the vendors' own GitHub Apps. mobile-delivery does not rebuild
what those vendors are already building.

## What this project is not

- **Not a general CI system.** It runs your app's own commands. It decides when they run,
  whether they passed, and what gets delivered.
- **Not flexible.** If you need many options, a more general tool will suit you better.
- **Not a flaky-test debugger.** Quarantine a flaky test with a reason, then fix it in
  ordinary work.

See [Decisions](decisions.md) for the reasoning behind each choice.
