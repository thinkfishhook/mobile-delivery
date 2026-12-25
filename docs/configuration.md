# delivery.json

Each app describes itself in `.github/delivery.json`. Every job reads the copy in the commit it
works on, so a change to this file takes effect for the commit that makes it. Run
`mobile-delivery validate` to check it.

Configuration is strict:

- **Unknown keys are refused** with `<key> is unknown`.
- **Strings must not be blank.**
- **Paths are relative to the repository root** and must stay inside it.
- A top-level `branch` is refused: set the delivery branch with the caller's `branch` input.

## Example

```json
{
  "app_id": "1234567890",
  "bundle_id": "com.example.app",
  "team_id": "ABCDE12345",
  "internal_group": "00000000-0000-0000-0000-000000000000",
  "baseline": "0000000000000000000000000000000000000000",
  "timezone": "America/New_York",
  "xcode": "26.6",
  "ios": {
    "project": "App.xcodeproj",
    "scheme": "App",
    "target": "App",
    "name": "App"
  },
  "verification": {
    "stages": {
      "commit": {
        "commands": [["xcodebuild", "test", "-scheme", "App", "-testPlan", "UnitTests",
                      "-resultBundlePath", "build/tests/UnitTests.xcresult"]],
        "test_reports": ["build/tests/UnitTests.xcresult"]
      },
      "acceptance": {
        "commands": [["xcodebuild", "test", "-scheme", "App", "-testPlan", "UITests",
                      "-resultBundlePath", "build/tests/UITests.xcresult"]],
        "test_reports": ["build/tests/UITests.xcresult"]
      }
    }
  },
  "release_notes": { "fallback": "Bug fixes and improvements." },
  "tester_notes": "Check sign-in, the main flows, small screens and large text."
}
```

## The app

| Key | Required | Meaning |
| --- | --- | --- |
| `app_id` | Yes | The App Store Connect app ID, a number such as `"1234567890"`. |
| `bundle_id` | Yes | The app's bundle ID. |
| `team_id` | Yes | The Apple Developer team ID. |
| `internal_group` | Yes | The ID of the TestFlight internal group that receives every build. |
| `baseline` | Yes | A commit. Builds whose commit count is below it are not tracked, so builds from before mobile-delivery raise no issues. Usually the delivery-branch tip when you adopt. |
| `timezone` | Yes | An IANA time zone, such as `"America/New_York"`. It decides the year and month in the [marketing version](records.md#marketing-versions). |
| `xcode` | Yes | The Xcode version every stage and Package uses, such as `"26.6"`. See [Xcode](runners.md#xcode). |

## `ios`

| Key | Required | Meaning |
| --- | --- | --- |
| `project` | Yes | The `.xcodeproj` holding the app target. Its signing is overlaid for the archive. |
| `workspace` | No | Archive through this `.xcworkspace` instead, for CocoaPods or multi-project apps. |
| `scheme` | Yes | The scheme Package archives. It must be shared. |
| `target` | Yes | The application target whose Release configuration is signed for distribution. |
| `name` | Yes | File name for the archive and IPA. |
| `profile_source` | No | [Provisioning profiles](provisioning.md). Use `discover` to read from Apple or `explicit` to require a complete supplied set. If omitted, supplying either profile input selects explicit mode. Otherwise the engine discovers profiles. |
| `embedded_targets` | No | [Extensions](build-files-and-extensions.md#sign-an-embedded-extension) and [Watch companions](build-files-and-extensions.md#sign-a-watch-companion) to sign. Each entry has `target`, `bundle_id` and an optional `kind` (`extension` by default, `watch_app` or `watch_extension`). |

Every bundle ID must be unique, and every target listed once.

## `verification`

### Stages

```json
"verification": {
  "stages": {
    "commit": { "commands": [], "test_reports": [] },
    "acceptance": { "commands": [], "test_reports": [] }
  }
}
```

`commit` is required and `acceptance` is optional. Each stage takes:

| Key | Required | Meaning |
| --- | --- | --- |
| `commands` | Yes | Commands to run in order, each a list of arguments, such as `["xcodebuild", "test", "…"]`. They run without a shell, in a clean snapshot of the commit, with no delivery secrets. At least one, none empty. |
| `test_reports` | Yes | JUnit directories (`TEST-*.xml`) or `.xcresult` bundles the commands write. At least one. Deleted before the commands run. Each must pass the [test gate](quarantine.md#the-test-gate). A path may belong to only one stage. |
| `evidence` | No | Extra directories kept with the run's evidence, such as lint reports. |
| `quarantine` | No | Tests to leave out: `[{ "test": "Target/Class/method", "reason": "…" }]`. See [Quarantine a failing test](quarantine.md#quarantine-a-failing-test). |
| `xcodebuild_wrappers` | No | Scripts or tools that run `xcodebuild` and pass their extra arguments on. See [Commands that wrap xcodebuild](quarantine.md#commands-that-wrap-xcodebuild). |

### The flat form

```json
"verification": {
  "commands": [["xcodebuild", "test", "…"]],
  "test_reports": ["build/tests/AllTests.xcresult"],
  "evidence": []
}
```

The older flat form still works and means what it always did: the whole Commit stage, with an
empty Acceptance stage. It can't be combined with `stages`.

The local `verify` command and the split workflows' `ci` action run every stage in order as one
gate.

## Notes for testers and users

| Key | Required | Meaning |
| --- | --- | --- |
| `tester_notes` | Yes | The TestFlight **What to Test** text for every build. The commit SHA is added after it. |
| `release_notes.directory` | No | Default `release-notes.d`. Markdown files (other than `README.md`) added or changed here since the last App Store release become that release's **What's New** text, up to 4,000 characters. |
| `release_notes.fallback` | Yes | The **What's New** text when no release note file changed. |

## Building

| Key | Default | Meaning |
| --- | --- | --- |
| `build_files` | `[]` | Files written into the archive worktree from secrets: `[{ "input": "SDK_PLIST", "path": "App/GoogleService-Info.plist", "encoding": "base64" }]`. See [Supply a file to the archive](build-files-and-extensions.md#supply-a-file-to-the-archive). |
| `build_environment` | `[]` | Names of environment variables the split workflows pass to verification and the archive, such as `["API_HOST"]`. Uppercase, unique, not reserved. Not supported by the Common Workflow. |
| `binary_checks.required_strings` | `[]` | Strings the built app binary must contain. |
| `binary_checks.forbidden_strings` | `[]` | Strings it must not contain, such as a staging host. Searched as UTF-8, UTF-16LE and UTF-16BE. |
| `testflight_internal_only` | `false` | Restrict every build to internal testers. See [Restrict a build to internal testers](build-files-and-extensions.md#restrict-a-build-to-internal-testers). |
| `build_numbering` | `reservation_sequence` | Split workflows only: `commit_count` numbers builds `<count>.<attempt>`. The Common Workflow always does, and refuses any other value. |
| `android_packages` | `[]` | Android SDK packages to install, for Kotlin Multiplatform apps whose iOS build needs Gradle. |

`build_files` rules: `input` follows the environment variable naming rule and isn't also in
`build_environment`. `path` is relative, contains no `.`, `..` or `.git` segment, no `\` or `:`,
and is unique ignoring case.

## Records

| Key | Default | Meaning |
| --- | --- | --- |
| `incident_marker` | `mobile-delivery` | The hidden marker that identifies mobile-delivery's issues. Lowercase letters, digits and dashes. Change it only when no issue is open. |
