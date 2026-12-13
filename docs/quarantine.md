# Keep the test gate strict

## The test gate

A stage passes only when every one of its test reports shows:

- at least one test;
- no failures or errors;
- **no skipped tests.**

Each stage lists its reports under `test_reports`: JUnit directories of `TEST-*.xml` files,
or Xcode `.xcresult` bundles. They are deleted before the commands run, so a stale report
never passes a stage.

Refusing skips may seem harsh. It catches a suite that quietly stopped running: an emulator
that never started, a test plan that lost its targets, a whole suite turned off with
`XCTSkip`. The headline says how many tests were skipped.

## Quarantine a failing test

To leave a test out while you fix it, list it under the stage's `quarantine` with the reason,
as `Target/Class` or `Target/Class/method`:

```json
"acceptance": {
  "commands": [["xcodebuild", "test", "-scheme", "App", "-testPlan", "UITests",
                "-resultBundlePath", "build/tests/UITests.xcresult"]],
  "test_reports": ["build/tests/UITests.xcresult"],
  "quarantine": [
    { "test": "AppUITests/LoginTests/testSignIn", "reason": "Simulator keyboard timeout, run 48623770745" }
  ]
}
```

Each `xcodebuild` command in the stage gets one `-skip-testing:<test>` argument per entry.
The test doesn't run, so it isn't counted as skipped, and the gate stays strict for every other
test.

The quarantine is never silent:

- the stage headline counts it, such as `1 command passed; 36 tests passed; 15 quarantined.`;
- the job summary lists each quarantined test with its reason.

Remove the entry once the test passes again. Don't also add an `XCTSkip` inside the test: it
isn't needed, and if the test ever runs it fails the gate.

Configuration refuses an entry that isn't `Target/Class` or `Target/Class/method`, an entry
listed twice, and an entry with a blank reason.

## Commands that wrap xcodebuild

Quarantine arguments go only to commands that run `xcodebuild`, directly or through `env` or
`xcrun`, such as:

```json
["xcodebuild", "test", "…"]
["xcrun", "xcodebuild", "test", "…"]
["env", "SIMULATOR=iPhone", "xcodebuild", "test", "…"]
```

Other commands, such as a lint script or a Swift policy tool, run exactly as written. A
script that reads its arguments as paths would otherwise break.

If a stage runs its tests through a script or Swift tool that calls `xcodebuild` itself, list
that script's path in the stage's `xcodebuild_wrappers`:

```json
"acceptance": {
  "commands": [["bash", "scripts/acceptance.sh", "-resultBundlePath", "build/tests/UITests.xcresult"]],
  "test_reports": ["build/tests/UITests.xcresult"],
  "xcodebuild_wrappers": ["scripts/acceptance.sh"],
  "quarantine": [{ "test": "AppUITests/LoginTests", "reason": "Fails since #25" }]
}
```

A command that runs a listed wrapper gets the same arguments a plain `xcodebuild` gets, so the
wrapper must pass its extra arguments on to `xcodebuild test`:

```bash
#!/bin/bash
set -euo pipefail
xcodebuild test -scheme App -testPlan UITests "$@"
```

Wrappers also receive the [unattended flags](runners.md#package-plugins-and-macros).

Configuration refuses two mistakes:

- a quarantine in a stage with no `xcodebuild` command and no wrapper, which would otherwise
  do nothing;
- a listed wrapper that none of the stage's commands runs.

## Hung tests

A UI test that hangs, for example in teardown, holds the Acceptance runner until the job's
timeout (`acceptance-timeout-minutes`, 180 by default). The job then ends cancelled without
naming the test. Two defenses:

- Pass `-test-timeouts-enabled YES` and a `-default-test-execution-time-allowance` to
  `xcodebuild`, so a hung test fails by name.
- Set `acceptance-timeout-minutes` near the suite's real duration.
