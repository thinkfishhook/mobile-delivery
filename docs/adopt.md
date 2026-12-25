# Adopt the Common Workflow

This guide takes an iOS app from no delivery automation to TestFlight builds on every push.
It takes an afternoon, most of it spent gathering Apple credentials. Moving an app that
already uses `ci.yml` and `testflight-deploy.yml`? Follow
[Move from split workflows](migrate.md) instead.

## Before you start

You need:

- **A GitHub plan with environments and rulesets for your repository.** Public repositories
  have them on every plan. Private repositories need GitHub Team or higher. On GitHub Free,
  a private repository can use only the split workflows; see
  [Private repositories on GitHub Free](private-repository-secrets.md).
- **At least one Mac runner** registered to the repository or its runner group, with runner
  version 2.334.0 or newer, Git, the GitHub CLI, Python 3, and the Xcode version and
  simulators your tests use. See [Run the runners](runners.md).
- **An App Store Connect app record** and an internal TestFlight group.
- **On your own Mac:** Java 21 and an authenticated GitHub CLI (`gh auth login`).

## 1. Install the command-line tool

Download `mobile-delivery-v<version>.zip` and its `.sha256` file from the
[releases page](https://github.com/thinkfishhook/mobile-delivery/releases). Check the zip,
unzip it somewhere stable and put its `bin` directory on your `PATH`:

```bash
shasum -a 256 -c mobile-delivery-v2.0.0.zip.sha256
unzip mobile-delivery-v2.0.0.zip -d ~/Tools
export PATH="$HOME/Tools/mobile-delivery/bin:$PATH"
```

Use the release that matches the commit your workflows pin. See
[Command line](cli.md) for every command.

## 2. Copy the example files

Copy the [Common Workflow example](https://github.com/thinkfishhook/mobile-delivery/tree/trunk/examples/common-workflow/.github)
into the app repository's `.github` directory:

| File | What it does |
| --- | --- |
| `workflows/common-workflow.yml` | Calls the Common Workflow on pushes and pull requests |
| `workflows/reconcile.yml` | Reconciles TestFlight with the receipts every hour |
| `workflows/check-signing.yml` | Checks signing, or App Store readiness, on demand |
| `workflows/app-store-release.yml` | Submits and releases to the App Store weekly, once enabled |
| `workflows/app-store-rollout.yml` | Pauses, resumes or completes a phased release |
| `delivery.json` | Describes the app and its stages |

Also copy the
[hold issue form](https://github.com/thinkfishhook/mobile-delivery/blob/trunk/examples/ISSUE_TEMPLATE/testflight-hold.yml)
to `.github/ISSUE_TEMPLATE/`. Keep any existing workflows that do unrelated work.

## 3. Describe the app

Edit `.github/delivery.json`. The [delivery.json reference](configuration.md) explains every
key. The ones to change first:

- `app_id`, `bundle_id`, `team_id` and `internal_group`, from App Store Connect.
- `baseline`: the current delivery-branch commit. Builds from before it are ignored.
- `xcode`: the Xcode version every stage uses, such as `"26.6"`.
- `ios`: the project or workspace, scheme, app target and archive name.
- `verification.stages`: the commands each stage runs and the test reports they write.

Put fast checks in the Commit stage and UI tests in the Acceptance stage:

```json
"verification": {
  "stages": {
    "commit": {
      "commands": [["xcodebuild", "test", "-scheme", "App", "-testPlan", "UnitTests",
                    "-destination", "platform=iOS Simulator,name=iPhone 17",
                    "-resultBundlePath", "build/tests/UnitTests.xcresult"]],
      "test_reports": ["build/tests/UnitTests.xcresult"]
    },
    "acceptance": {
      "commands": [["xcodebuild", "test", "-scheme", "App", "-testPlan", "UITests",
                    "-destination", "platform=iOS Simulator,name=iPhone 17",
                    "-resultBundlePath", "build/tests/UITests.xcresult"]],
      "test_reports": ["build/tests/UITests.xcresult"]
    }
  }
}
```

Every command must leave a test report, and every report must show at least one test and
no failures or skips. Check that the commands pass on your Mac first.

If the app copies a secret file into the build, such as `GoogleService-Info.plist`, or embeds
an extension such as a widget, see
[Build files and app extensions](build-files-and-extensions.md).

## 4. Point the callers at your app

In every workflow file:

- Set `branch` to your delivery branch, such as `main`.
- Replace `0000000000000000000000000000000000000000` with the full commit SHA of the
  release you installed. Every mobile-delivery `uses:` line must name the same SHA.
- Set `runner` to the JSON `runs-on` value for your Macs, such as
  `'["self-hosted", "macOS", "ARM64"]'`. To keep every job off GitHub-hosted runners, set
  `light-runner` to the same value.
- In `reconcile.yml` and `check-signing.yml`, replace `macos-26` with your runner labels.

See the [Common Workflow reference](common-workflow.md#inputs) for the optional inputs.

## 5. Create the environment, switches and secrets

From the app checkout, create the `ios-delivery` environment and set both switches off:

```bash
gh api --method PUT 'repos/{owner}/{repo}/environments/ios-delivery'
gh variable set IOS_DELIVERY_ENABLED --body false
gh variable set IOS_APPSTORE_ENABLED --body false
```

In the repository's **Settings** > **Environments** > **ios-delivery**, limit
**Deployment branches** to your delivery branch alone. Then store the six core credentials as
[Delivery credentials](credentials.md) describes. Prepare these items before the first run.

- An App Store Connect API key with access to Certificates, Identifiers & Profiles.
- An Apple Distribution certificate, exported as a `.p12`, and its password.
- [One manual App Store profile per target](provisioning.md) registered with Apple.
  Leave the profile inputs out for discovery.
- A fine-grained GitHub token for receipts.

## 6. Check the setup

From the app checkout, run:

```bash
mobile-delivery callerChecks
mobile-delivery stage commit
```

`callerChecks` validates every workflow that calls mobile-delivery: the pins, permissions,
job names and secrets. `stage commit` runs your Commit stage on a clean snapshot of `HEAD`
with the pinned Xcode. Fix anything either reports.

!!! warning "Receipt tags start workflows"
    Deploy internal pushes `deploy/testflight/…` tags, and the App Store workflows push
    `submit/appstore/…` and `deploy/appstore/…` tags. A workflow triggered by every push
    also runs for these. Give such workflows a branch filter, or add
    `tags-ignore: ['deploy/**', 'submit/**']`.

## 7. Watch the stages with delivery off

Commit the new files and push them to the delivery branch, or open a pull request.
With delivery off, the run shows Signoff, Commit stage and Acceptance stage, and skips
Package and Deploy internal. Fix any red stage before going further.

## 8. Turn delivery on

Dispatch **Check signing and App Store readiness** with `verify-signing`, and wait for it to
pass:

```bash
gh workflow run check-signing.yml -f operation=verify-signing
```

Then turn delivery on:

```bash
gh variable set IOS_DELIVERY_ENABLED --body true
```

The next push to the delivery branch runs all five jobs. When it finishes:

- Deploy internal's summary names the build, such as `26.12.01/1686.1`;
- the repository has the tag `deploy/testflight/26.12.01/1686.1`;
- your internal testers can install the build once Apple finishes processing it.

## 9. Protect the branch

Require the Commit stage before anything merges, and let pull requests merge themselves.
See [Integrate a change](integrate.md#protect-the-delivery-branch).

## Next

- [Integrate a change](integrate.md): sign off, push or open a pull request.
- [When something is red](when-red.md): read a failure and recover.
- [Release to the App Store](app-store.md), when you're ready.
