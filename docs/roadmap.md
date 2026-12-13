# Roadmap and open questions

What isn't built yet, what isn't decided yet, and what the project knows it gets wrong. When an
item is settled, it moves to [Decisions](decisions.md).

## Next

- **Release 2.0.0.** The Changelog's Unreleased section is ready. Apps that already pin a `trunk`
  commit commented `# v2.0.0` should move to the release commit once it's tagged.
- **Fix the split examples' pins.** The `quickstart`, `xcode`, `kmp` and `legacy` examples pin
  `reconcile@…` to the 1.1.1 commit, which has no `reconcile` action. They should use the same
  placeholder as the Common Workflow example.

## Not built yet

- **Issues for a red delivery branch.** A failed Commit or Acceptance stage on the delivery branch
  shows in the run, but opens no issue. Whether it should, and how to avoid noise from a branch
  that's red for an evening, needs its own discussion. *Accelerate* would say stop the line; a
  one-person shop may want a single issue per red streak.
- **AI review holds.** The decided routing (a P1 finding files a hold that blocks App Store
  promotion; P2 to P4 become ordinary issues) is not implemented. The local review hook's schema
  still rates findings P0 to P3, with a separate `blocksPush` flag. See
  [D22](decisions.md#d22-ai-review-advises-a-hold-blocks-promotion).
- **`build_environment` in the Common Workflow.** Apps that need build-time environment values
  stay on the split workflows.
- **`signoff --push`.** Signing off a direct push needs a temporary branch so GitHub has the commit
  first. One command could push, sign off and fast-forward.
- **Google Play delivery.** The vocabulary (audience, promotion, rollout) was chosen to fit Play's
  tracks, but there's no Android path.
- **Retrying a simulator that failed to launch.** It's now reported as a runner problem, but not
  retried automatically.

## Open questions

- **Retire the state branch?** The reservation ledger lives on `mobile-delivery-state`. Receipt
  tags and App Store Connect may hold enough to replace it.
- **Manual deploys of other branches.** Limiting `ios-delivery` to the delivery branch blocks a
  manual TestFlight Deploy of any other branch. Is that the right trade?
- **The admin bypass.** It lets a direct push land unsigned or red. Is the speed worth it?
- **Acceptance stage latency.** With UI suites around 90 minutes and frequent pushes, the tip stays
  pending and the day's last commit delivers overnight. That's accepted for now. Pull requests
  don't run UI tests, so regressions show up on the delivery branch.
- **Feature flags.** Deploying is not releasing, but mobile-delivery doesn't yet help release a
  feature separately from the build.
- **Code-quality signals.** Mutation testing, CRAP scores and cyclomatic complexity may be worth
  running somewhere. Where, and whether they gate anything, is undecided.
- **Hosted review.** The optional `ai-review` action files every finding as an issue, while the
  repository's working agreement calls the automatic finding-issue prototype retired. Keep the
  action, or retire it too?
- **"No personal-token secret."** The working agreement says no personal-token secret is part of the
  workflow, but receipts need `IOS_RECEIPT_TOKEN`, a fine-grained token. The agreement's wording
  should say what it means.

## Vocabulary the code still gets wrong

The [Glossary](glossary.md) promises that every message uses its words. These don't yet:

- **"pipeline"** in the command line's help text ("Mobile delivery pipeline commands", "Run one
  pipeline stage"), in some App Store and Reconcile deliveries messages, and in the evidence
  directory `build/pipeline/` and concurrency groups `pipeline-commit-*` and
  `pipeline-acceptance-*`.
- **"sweep"** as the engine's internal name for the `reconcile` operation, visible in some logs.
- **"Maintenance"** in a few Unreleased Changelog entries written before the rename.
- A source comment says release notes become the TestFlight notes; they become the App Store's
  **What's New**.

Renaming the directory and concurrency groups changes paths and queue names that runs depend on,
so it belongs in a release that says so.
