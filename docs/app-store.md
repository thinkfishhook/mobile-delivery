# Release to the App Store

TestFlight delivery runs on every push. App Store release is a separate, slower decision: a
scheduled workflow submits the newest eligible TestFlight build for App Review and releases it.
It stays off until you turn it on.

## Before you enable it

1. **Ship the app's first release by hand** in App Store Connect, so automation has approved
   metadata to reuse.
2. **Clear anything unfinished:** draft versions and open review submissions.
3. **Run the preflight:**

    ```bash
    gh workflow run check-signing.yml -f operation=app-store-preflight
    ```

    Review the blockers it reports. Preflight reads the last release's listing localizations
    to check that the source is available. It can do this even when there is no eligible
    TestFlight build. Submission readiness is checked on the new draft during promotion.

4. **Check the rest yourself:** the release schedule in `app-store-release.yml`, the receipt
   token's expiry, and that the candidate build kept its symbols.
5. **Turn the switch on:**

    ```bash
    gh variable set IOS_APPSTORE_ENABLED --body true
    ```

## Release

`app-store-release.yml` runs on its schedule (Wednesday 07:00 in the example) and on demand. It:

1. picks the newest eligible TestFlight build;
2. submits it for App Review, as a phased release unless you asked for everyone at once, and
   writes the `submit/appstore/<version>/<build>` receipt.

Apple releases the version once it passes review. The next Reconcile deliveries run then writes
the `deploy/appstore/<version>/<build>` receipt.

A build is eligible when it, in this order:

1. has a TestFlight receipt;
2. may go to the App Store, so it isn't [internal only](build-files-and-extensions.md#restrict-a-build-to-internal-testers);
3. is valid and unexpired in App Store Connect;
4. is newer than the last App Store release;
5. has a marketing version not yet on the App Store;
6. is not held.

The run summary names the first rule each newer build failed.

To submit now, or to retry, dispatch the `promote` operation with a reason:

```bash
gh workflow run app-store-release.yml -f operation=promote -f reason="Fix for the sign-in crash" -f rollout=phased
```

Use `rollout=all` to release to everyone at once. If Apple still has an open review submission,
resolve it in App Store Connect before you retry.

## Control a phased rollout

`app-store-rollout.yml` changes the active phased release:

| Operation | Effect |
| --- | --- |
| `pause` | Stops automatic updates. People can still download the current version by hand. |
| `resume` | Continues the phased release. |
| `release-to-all` | Releases to everyone now. |

```bash
gh workflow run app-store-rollout.yml -f operation=pause -f reason="Crash reports from 26.12.01"
```

Rollout runs in its own queue, `ios-rollout`, so it never waits behind a delivery.

## Hold a build

A **hold** keeps a bad build out of the App Store. File a **Hold a TestFlight build** issue from
the [hold form](https://github.com/thinkfishhook/mobile-delivery/blob/trunk/examples/ISSUE_TEMPLATE/testflight-hold.yml),
with the exact version and build number. It gets the `testflight-hold` label. Create that label
if Reconcile deliveries hasn't yet, and exempt it from any stale-issue automation.

While the hold is open, no release promotes that build or any build that doesn't contain the fix.
To lift it:

- **Fixed:** close the hold from the fixing commit, with `Fixes #<number>` in its message. Builds
  that contain that commit become eligible.
- **False alarm:** close the hold yourself, without a fix.

Automation never lifts a hold. A hold closed by a bot or an unknown actor, without a fix, still
blocks.

If the build is already in review or rolling out, a hold doesn't stop it. Remove it from review in
App Store Connect, or pause the rollout.

## Receipts to check

| After | Receipt |
| --- | --- |
| Submission | `submit/appstore/<version>/<build>` |
| Release | `deploy/appstore/<version>/<build>` |

Reconcile deliveries repairs a missing App Store receipt and reports the App Store state in its
summary, such as `appstore/26.11.01: released to all users`.
