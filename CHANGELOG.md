# Changelog

All notable changes are documented here in the [Keep a Changelog](https://keepachangelog.com/en/1.1.0/)
format. Releases use [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- Discover provisioning profiles from Apple during Check signing and packaging. The product
  team owns renewal and capability changes. Each bundle must match one active manual App
  Store profile and the package manifest records its UUID. Explicit profile sets remain
  supported. See [Provisioning profiles](https://thinkfishhook.github.io/mobile-delivery/provisioning/).
- Sign a single-target Watch companion and its nested extensions alongside phone widgets.
  Declare `watch_app` and `watch_extension` in `ios.embedded_targets`. Archive and IPA checks
  verify each product in its expected container with a separate profile.
- A documentation site built with MkDocs from `docs/`: why mobile-delivery works the way it
  does, a tour of how a change ships, a glossary, a decision record, setup and day-to-day guides,
  and references for the Common Workflow, `delivery.json`, the command line, actions and records.
  The **Docs** workflow builds it strictly on every pull request and publishes it to GitHub Pages
  when the `DOCS_PAGES_ENABLED` variable is `true`. The hosted and local review pages are merged
  into one Code review page, and the 1.1 upgrade guide into Versions and upgrades.
- Stage headlines name runner problems: when every failure is a simulator that could not
  launch the test runner, or the disk is full, the headline reads `Runner <name> needs
  attention: …` with the free disk space, and the failure is classified as infrastructure.
  Every stage run warns when the runner has under 20 GB free.
- A stage's `quarantine` lists tests to leave out, each with a reason. The engine adds one
  `-skip-testing` argument per test to the stage's commands that run `xcodebuild`, or a script
  listed in the stage's `xcodebuild_wrappers`; other tools, such as lint scripts, run as
  written. The headline counts quarantined tests and the job summary lists each with its
  reason. It replaces skipping a test in two places: an `XCTSkip` in the test and a
  `-skip-testing` argument in the command.
- `docs/credentials.md` documents every `ios-delivery` key: what it is, which job reads
  it, where to get it and the `gh secret set` command that stores it. A test fails when the
  Common Workflow or its example binds a secret the page does not cover.
- Set `testflight_internal_only` to `true` to restrict CI and manual TestFlight
  builds to internal testers at export. Reruns preserve the sealed IPA and App
  Store promotion skips restricted builds. The default export remains eligible
  for public distribution.
- On 2026-12-01, Xcode 27.2 exported a signed Drippy fixture and its widget
  as version `26.12.01`, build `9.1`. After upload, App Store Connect reported
  `processingState=VALID` and `buildAudienceType=INTERNAL_ONLY`. Apple restricts
  this audience to internal testing. [Apple’s build audience definitions](https://developer.apple.com/documentation/appstoreconnectapi/buildaudiencetype)
- Stages: `verification.stages` splits checks into a Commit stage that gates
  integration and an Acceptance stage that gates promotion. The flat list remains the
  whole Commit stage, and existing verification still runs every stage before packaging.
- `mobile-delivery stage commit`, `stage acceptance`, `signoff` and `signoff check` run the
  same way locally and in Actions. Signoff posts a `signoff` commit status after the
  Commit stage passes on a clean snapshot of the exact pushed commit.
- The **Common Workflow**, with `Signoff`, `Commit stage` and `Acceptance stage` jobs,
  their composites and an [example caller](https://github.com/thinkfishhook/mobile-delivery/tree/trunk/examples/common-workflow/.github). A signed-off commit
  passes the Commit stage on Linux; other commits run it on the app's runner. Acceptance
  runs on integration pushes, newest tip wins. Failures name the stage, the failing tests
  and what they block. See [the Common Workflow guide](https://github.com/thinkfishhook/mobile-delivery/blob/trunk/docs/common-workflow.md).
- `Package` and `Deploy internal` jobs in the `Common Workflow`, so one run per integration
  push shows Commit stage, Acceptance stage, Package and Deploy internal, and UI tests run
  once. Package packages only a Candidate: it checks this run's stage jobs through the
  Actions API before reserving a number. Deploy internal uploads only that sealed package
  and re-checks the branch tip before upload. A superseded commit is skipped, not cancelled.
  Only these jobs bind secrets, always from the `ios-delivery` environment, and they first
  check that each credential is set and the run is an integration push. New `package prepare` and `deploy internal` commands, `package` and
  `deploy-internal` composites, and Package and Deploy internal incident reporting. The
  [example](https://github.com/thinkfishhook/mobile-delivery/tree/trunk/examples/common-workflow/.github) replaces `ci.yml` and `testflight-deploy.yml`; see the
  [migration steps](https://github.com/thinkfishhook/mobile-delivery/blob/trunk/docs/migrate.md).

### Changed

- Delivery now installs `asc` 7.21.6 on macOS and Linux. Local archives require that version
  on `PATH`. Release notes updates specify the app that owns the draft, and version reads
  also support listings that only return `appVersionState`.
- Package's archive and every stage command that runs `xcodebuild` directly skip Xcode's
  package plugin and macro approval (`-skipPackagePluginValidation -skipMacroValidation`).
  CordKeeper's Commit stage failed on a runner after a SwiftLint plugin update, waiting for
  an approval nobody could give. Scripts listed in a stage's `xcodebuild_wrappers` get them
  too.
- A local `stage` or `signoff` uses the installed Xcode that `.github/delivery.json` names
  when the Mac's default Xcode is another version, as Actions does. Without one it says
  which versions are installed and how to fix it, instead of `Expected Xcode 26.6; found
  Xcode 27.2`. The guide says how to install the CLI.
- `TestFlight Deploy` may be manual-only, with no `workflow_run` trigger, beside the Common
  Workflow. Its caller errors now say what to change.
- The shared Pipeline is now the **Common Workflow**, since what apps share is one GitHub
  Actions workflow. Callers use `.github/workflows/common-workflow.yml@<sha>` and name the
  job `Common Workflow`, so checks read `Common Workflow / Commit stage`. The example moved
  to `examples/common-workflow` and the guide to `docs/common-workflow.md`. Drippy's caller
  on `b5405f7` keeps working until it moves its pin.
- `docs/glossary.md` defines every word the messages and issues use; issue and log text
  says **Reconcile deliveries** in place of "sweep".
- A local `stage` or `signoff` removes the Xcode DerivedData its finished source snapshot
  left. During the Drippy trial a signing-off Mac went from 60 to 40 GB free in a day.
- **Breaking:** the `maintenance` composite is now `reconcile`, named **Reconcile
  deliveries**, and its `sweep` operation is `reconcile`. Point callers at
  `thinkfishhook/mobile-delivery/reconcile@<sha>` and rename `sweep` in dispatch choices.
  The example callers split the diagnostics into their own **Check signing and App Store
  readiness** workflow, so **Reconcile deliveries** offers only `reconcile` and `audit`.
- Every delivery issue reads the same way: a title naming the thing in plain words, then
  **What's wrong**, **Does it matter?**, **What to do** and **How this closes**. Package and
  Deploy internal failure issues fold the run details under **Details**. The bare
  `Owner action required:` line and the `[needs-owner]` title prefix are gone; the
  `needs-owner` label still marks them. A TestFlight build no commit counts to says it was
  most likely uploaded before the pipeline and how to stop tracking it.
- A receipt incident for a build below `baseline` closes once `baseline` moves past it,
  even while TestFlight still has the build. A receipt incident the sweep no longer reports
  but cannot confirm settled stays open as `State: WAITING` and says what closes it, in
  place of a stale `State: OPEN`.
- A failed archive with build files reports up to ten of Xcode's `error:` lines, such as a
  missing shared scheme, in place of `build output was suppressed`. Its output goes to a
  private temporary file that is deleted, and a line that quotes a file value is withheld.
  Drippy's archive failed at once on a scheme it never shared, and the job named no cause.
- An archive that a provisioning profile refuses for a missing capability or entitlement is
  an owner action naming the profile, the target and the secret to set again. Drippy's
  first archive after adding Sign in with Apple failed with a headline that asked for a
  rerun and showed only `Xcode reported:`. Other archive failures now put the first Xcode
  error in the headline, with paths relative to the source.
- An owner action in Package or Deploy internal gives its incident a `needs-owner` label and
  a next step that names the fix, such as the secrets to set. Drippy's missing-secret
  incident said to rerun Package, which fails the same way until the secret exists.
- On self-hosted runners, Acceptance and Package remove their workspace's `build` directory
  and the Xcode DerivedData of their workspace and of finished `delivery-source-*`
  snapshots when they finish, print the free space left and warn under
  20 GB. Drippy's runner host filled up and failed a build with `No space left on device`.
- The Common Workflow's Package always numbers a build `<commit count>.<attempt>`, whatever
  `.github/delivery.json` says. Drippy had no `build_numbering`, so its first build took
  `198.1.4` from the sequence instead of `536.1`. Package stops before reading anything
  when `build_numbering` is set to anything but `commit_count`, refuses a shallow checkout,
  and names the existing build when a count would not sort above it. The split `ci.yml`
  flow keeps its setting.
- Maintenance explains a two-part TestFlight build whose count matches no first-parent
  commit and how to stop auditing it, in place of `No delivery-branch commit has count N`.
- Package decodes build file and extension profile entries with line breaks, and its
  credential check names an entry that is not base64 before anything is reserved. A
  Drippy entry failed only after reservation, with a headline that asked for a rerun.
- Composites restore and save the engine's Gradle cache only on GitHub-hosted runners.
  Self-hosted runners keep `~/.gradle` between jobs, and moving it through the Actions
  cache took minutes on every new pin.
- Common Workflow callers grant `contents: write, actions: read, checks: read, issues: write,
  statuses: read`, pass `delivery-enabled`, and name the job
  `Common Workflow`. The reporter accepts role `package` and finds a reusable workflow's job by
  its own name.

### Fixed

- App Store preflight reads the released version's listing localizations. Previously it asked
  `asc validate` to check whether that live version could be submitted again, which failed
  after the first release. Promotion still validates the new draft before submission.

### Removed

- The retired Connector review prototype modules and their tests. Issues it published
  keep their native evidence when hosted review updates them.

## [1.2.0] - 2026-11-28

### Added

- Apps can opt in to commit-count build numbers for verified CI packages. Preparation
  reservations preserve existing package and receipt identities and keep manual builds unique.
- Recover matching count-based receipts written by older maintenance runs through the sealed
  reservation and exact Apple build identity, preserving the original tag.

### Changed

- Default callers use ordinary PR verification and native rebase auto-merge, with inline
  advisory Codex App review. Integration commits retain signed preparation and deployment.
- Retired the active review-only bot PR prototype; API-based review remains optional.

## [1.1.2] - 2026-11-22

### Fixed

- Local review checks shallow boundaries only in requested source ancestry, so unrelated
  tooling refs cannot block complete app histories. Relevant shallow histories still fail.
- Trusted local configuration can add exact dependency commit views to read-only review
  context. Missing or invalid views fail; context changes invalidate cached decisions,
  and findings remain anchored to outgoing app source. No automatic fetch or execution.


## [1.1.1] - 2026-11-21

### Fixed

- Codex review retains the CLI transport host needed for immutable Git MCP context;
  model shell/code/browser/write capabilities remain disabled.
- Boundary reporting callers require Checks read for check-run annotation access, alongside
  Contents/Actions read and Issues write. Missing Checks read or unnecessary Checks write
  is rejected by caller policy. Update reporter job permissions when upgrading; v1.1.0
  packages and reserved identities remain compatible. Existing release tags/assets stay immutable.

## [1.1.0] - 2026-11-21

### Upgrade contract

- Additive minor release with ten public action entry points and retained legacy callers.
  Native/main and KMP/trunk copy-in workflows split deterministic CI/preparation,
  exact-package TestFlight deployment and non-gating hosted review. Dependabot PRs verify
  once without deployment. All used shared actions must keep one coherent full SHA.
- `callerChecks` validates app workflow boundaries without requiring tool source files.
  The standalone CLI includes the local review runtime, schema, prompts and documentation.
- Schema-1 packages and receipts remain readable. New schema-2 reservations must retain
  compatible readers during rollback; v1.0.2 cannot read the new reservation format.
  See `docs/upgrade-v1.1.md` for pinning, recovery and evidence requirements.


### Added

- Independent hosted Codex/Claude review of exact landed ranges, actionable P1–P3 and urgent
  P0 issues, stable-anchor deduplication and visible non-gating operation failures.
- Shared Claude/Codex pre-push risk review with exact multi-ref history, read-only committed
  context, priority-independent risk decisions, scoped acceptance and safe hook composition.
- Independent workflow-boundary CI/TestFlight incident reporting, bounded named-test
  diagnostics, serialized deduplication, exact credential recovery and preserved human triage.
- Additive `ci` and `testflight-deploy` entry points: frozen-source verification and signed
  preparation, exact-package automatic upload, and manual branch build/upload without CI.
  Current-head admission, bounded retention and attempt-aware recovery preserve legacy callers.
- Signed-package preparation reservations with branch-safe three-component build numbers,
  schema-2 source/app/run provenance, sealed package recovery and manual-origin release guards.
  Existing all-in-one callers, schema-1 packages and receipt identities remain supported.
- Public `verify` and `select-xcode` composite actions with read-only caller permissions
  and no credential inputs, plus policy checks and credential-free composite self-tests.
- Verification-only workflow examples and the runner Xcode selection contract.

## [1.0.2] - 2026-11-04

### Fixed

- Credential incidents close as completed after the secret next works: authenticated App
  Store Connect use, a validated signing identity and profile, or a new receipt write.
- Real TestFlight deliveries interrupted by cancellation keep their existing evidence when
  the runner can still upload it. Superseded runs still upload nothing.

### Removed

- Consumer-specific cutover and observation notes from the tracked tree.

## [1.0.1] - 2026-11-03

### Added

- A portfolio acceptance evidence guide covering scheduled runs, receipt triggers,
  grouped upgrades, runner queue measurements and seven-day hosted macOS billing.

## [1.0.0] - 2026-11-03

### Added

- Failure annotations from every available JUnit and Xcode result bundle, including after a
  non-zero test command. Step summaries and `run-summary.json` retain every failing test.
- Quiet successful verification logs with command durations and per-report test totals;
  failed commands expose a collapsed output tail while full logs remain in evidence.
- One actionable verification issue per red streak, updated with new, persistent and
  recovered failures, suspect commits, reproduction commands and evidence links.
  Receipt-confirmed delivery closes it as completed with the fixing commit and build;
  superseded untested commits do not change it.
- A bounded, redacted, versioned JSON block in red-streak issues for agent consumers.
- `needs-owner` labels and explicit remediation for credential, receipt and Apple-state
  incidents; ordinary test failures remain agent-actionable.
- A fail-closed, read-only workflow drain helper for repository cutovers.
- Separate TestFlight, maintenance, App Store release and rollout composite actions.
- A cached engine with an isolated Java runtime and automatic configured-Xcode selection.
- Caller queue and permission checks with paste-ready corrections.
- Internal credential-routing, retention and phase-order checks for every composite.
- A standalone CLI zip and SHA-256 checksum; running the CLI requires JDK 21 but not Gradle.
- A copy-in native Xcode/KMP quickstart and grouped GitHub Actions updates.

### Changed

- v1 targets Fish Hook's portfolio through the public `thinkfishhook/mobile-delivery`
  repository, with full-SHA composite pins and grouped Dependabot upgrades.
- Quickstart guidance excludes receipt tags from push workflows and avoids duplicate CI
  for Dependabot branch pushes and pull requests.
- Superseded pushes cancel themselves without verification or delivery work. TestFlight
  callers must grant `actions: write`; policy failures print the required correction.
- Candidate release packages may read the upcoming stable changelog section before its
  date is known. Stable release tags still require a dated, non-empty version section.
- Disabled TestFlight pushes and schedules still verify the app without publishing.
- App build values remain ordinary named environment values declared in `build_environment`.
- Holds keep blocking until explicitly resolved, and relevant hold details appear in preflight.
- Workflow discovery reads the composite in each run's exact caller revision.

### Removed

- Legacy phase and setup actions, reusable delivery workflows, and their caller examples and validators.
- Combined app-build secrets, the tool-download token, and duplicate runner-label inputs.

### Fixed

- Maintenance refreshes delivery-branch history before selecting commits.
- Engine checks read complete Xcode version output.
- Verification parses failed-command reports and preserves structured failure evidence
  instead of hiding failures in the evidence archive.
- Duplicate ordinary delivery incidents are retired when a red-streak issue owns verification.
- Expired, not-yet-valid or mismatched distribution certificates and provisioning profiles
  fail before signing with secret names, validity dates when available and replacement commands.
- Rejected App Store Connect keys and receipt tokens identify the affected secrets and
  `gh secret set ... --env ios-delivery` remediation without exposing credential values.
- Disabled TestFlight verification exposes the verified commit through its `sha` output.
- Invalid named build values report the `build_environment` setting that needs correction.

### Security

- Signing commands keep passwords out of process arguments and serialize shared runner signing state.
- Credential source validation rejects indirect or misrouted secret access.
