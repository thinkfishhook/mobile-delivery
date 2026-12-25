# Delivery credentials

Every app keeps its delivery credentials in its own `ios-delivery` environment, which only
the delivery branch may use. This page lists each key: what it is, which job reads it, where
it comes from and how to store it. See [Credentials](common-workflow.md#credentials) for why
the environment is the only place.

[Profile discovery](provisioning.md) is the default. The product team creates and renews
profiles in Apple Developer. The team API key needs read access to Certificates,
Identifiers & Profiles. Only explicit signing requires profile secrets.

Run each command from the app checkout, so `gh` picks the app repository. A command either
reads the value from a file on stdin or prompts for it. Never pass a value as an argument:
it would stay in your shell history and process list. Rerun the same command to rotate a
key. `gh secret list --env ios-delivery` shows names and update dates, never values.

Store base64 values on one line. macOS `base64` writes one line already; `tr -d '\n'` keeps
the same command right on Linux, whose `base64` wraps at 76 characters. Package ignores line
breaks in build file and extension profile entries, but not in the signing keys.

| Key | Read by | Required |
| --- | --- | --- |
| `ASC_KEY_ID` | Package, Deploy internal, Reconcile deliveries, Check signing with discovery, App Store release and rollout | Always for delivery |
| `ASC_ISSUER_ID` | Package, Deploy internal, Reconcile deliveries, Check signing with discovery, App Store release and rollout | Always for delivery |
| `ASC_PRIVATE_KEY` | Package, Deploy internal, Reconcile deliveries, Check signing with discovery, App Store release and rollout | Always for delivery |
| `IOS_DISTRIBUTION_P12_BASE64` | Package, Check signing | Always |
| `IOS_DISTRIBUTION_P12_PASSWORD` | Package, Check signing | Always |
| `IOS_PROFILE_BASE64` | Package, Check signing | Explicit signing only |
| `IOS_RECEIPT_TOKEN` | Deploy internal, Reconcile deliveries, App Store release | Always |
| `IOS_BUILD_FILES` | Package | When `.github/delivery.json` declares `build_files` |
| `IOS_EMBEDDED_PROFILES` | Package, Check signing | Explicit signing with embedded targets |

Package and Deploy internal check their keys before they read the ledger or reserve a
`<commit count>.<attempt>` build number ([Build numbers](common-workflow.md#build-numbers)). A missing key, or a build file or extension profile entry that is not
base64, fails the job with one line that names it, such as
``✗ Package: `ios-delivery` environment is missing `ASC_KEY_ID`.`` Add the key, then use
**Re-run failed jobs**.

## App Store Connect API key

One team API key serves every job that talks to App Store Connect: upload, TestFlight
group assignment, receipts, Reconcile deliveries and App Store release. In
[App Store Connect](https://appstoreconnect.apple.com), open **Users and Access** >
**Integrations** > **App Store Connect API** > **Team Keys**, and generate a key with the
**App Manager** role. The page shows the issuer ID above the key list and the key ID in
the key's row. Download the `.p8` file at once: Apple offers it only once. Revoke the key
there to rotate it, then store all three values again.

### `ASC_KEY_ID`

The key's ten-character key ID. Raw text.

```sh
gh secret set ASC_KEY_ID --env ios-delivery
```

### `ASC_ISSUER_ID`

The team's issuer ID, a UUID. Raw text.

```sh
gh secret set ASC_ISSUER_ID --env ios-delivery
```

### `ASC_PRIVATE_KEY`

The downloaded `AuthKey_<key ID>.p8` file, unchanged: a PKCS#8 PEM private key, including
its `BEGIN` and `END` lines. Raw, not base64.

```sh
gh secret set ASC_PRIVATE_KEY --env ios-delivery < AuthKey_ABC123DEFG.p8
```

## Signing

Package signs the archive with one Apple Distribution identity and an App Store profile
for each bundle ID. **Check signing** (`verify-signing`) checks the same values without building.

### `IOS_DISTRIBUTION_P12_BASE64`

The Apple Distribution certificate with its private key. In **Keychain Access**, select
the login keychain, open **My Certificates**, and find **Apple Distribution: <team>**
(older teams: **iPhone Distribution: <team>**). Expand it to confirm a private key sits
under it, then choose **File** > **Export Items…**, save as a `.p12` file and set a
password. Without the private key the export is useless. Base64, one line.

```sh
base64 < distribution.p12 | tr -d '\n' | gh secret set IOS_DISTRIBUTION_P12_BASE64 --env ios-delivery
```

### `IOS_DISTRIBUTION_P12_PASSWORD`

The password you set when exporting the `.p12`. Raw text.

```sh
gh secret set IOS_DISTRIBUTION_P12_PASSWORD --env ios-delivery
```

### `IOS_PROFILE_BASE64`

For [explicit signing](provisioning.md#keep-explicit-profiles) only.

The host app's App Store provisioning profile. In the
[Apple Developer portal](https://developer.apple.com/account/resources/profiles/list), open
**Certificates, IDs & Profiles** > **Profiles**, add a profile of type
**Distribution** > **App Store Connect**, choose the app's bundle ID and the same Apple
Distribution certificate, and download the `.mobileprovision`. Base64, one line.

```sh
base64 < App.mobileprovision | tr -d '\n' | gh secret set IOS_PROFILE_BASE64 --env ios-delivery
```

A profile carries the capabilities its App ID had when it was generated. When the app adds
one, such as Sign in with Apple, enable it on the App ID, regenerate the profile, and set
the secret again. Until then Package stops with an owner action that names the profile,
the target and the missing capability.

## Receipts

### `IOS_RECEIPT_TOKEN`

A fine-grained GitHub token that writes the immutable receipt tags: `deploy/testflight/…`
after an upload, `submit/appstore/…` after an App Store submission and `deploy/appstore/…`
after a release. Reconcile deliveries uses it to repair receipts. On GitHub, open
**Settings** > **Developer settings** > **Personal access tokens** > **Fine-grained
tokens** > **Generate new token**. Choose the app's organization as resource owner,
**Only select repositories** with just the app repository, and the repository permissions
**Contents: Read and write** and **Workflows: Read and write**. GitHub requires Workflows
when a receipt points to a commit that changes workflow files. Set an expiration and record
the date where the team tracks renewals; an expired token fails Deploy internal after the
upload, and a rerun then writes the receipt. Raw text.

```sh
gh secret set IOS_RECEIPT_TOKEN --env ios-delivery
```

## App files and extensions

Use matching environment secret names to pass complete JSON objects through the Common
Workflow. A composite action in a job that declares the environment can also compose its
input from individual secrets. See [GitHub’s reusable workflow rules](https://docs.github.com/en/actions/how-tos/reuse-automations/reuse-workflows).

### `IOS_BUILD_FILES`

A JSON object that maps each `input` declared in `build_files` in `.github/delivery.json`
to that file's contents, base64. Package writes each file into the archive worktree
before it builds and removes it afterwards. Typical files are an SDK's client
configuration, such as Firebase's `GoogleService-Info.plist` from the
[Firebase console](https://console.firebase.google.com) > **Project settings** >
**General** > **Your apps**, and an app's release-only `.xcconfig`. Keep each file out of
Git and store it as its own secret:

```sh
base64 < GoogleService-Info.plist | tr -d '\n' | gh secret set SDK_PLIST_BASE64 --env ios-delivery
```

Then compose the object in the caller, one property per declared input:

```yaml
IOS_BUILD_FILES: '{"SDK_PLIST":"${{ secrets.SDK_PLIST_BASE64 }}"}'
```

Package reports an empty entry by its input, such as
``✗ Package: `ios-delivery` environment is missing `IOS_BUILD_FILES` entry `SDK_PLIST`.``

### `IOS_EMBEDDED_PROFILES`

For explicit signing only. Discovery avoids storing these bytes in GitHub and works when
the combined JSON exceeds [GitHub’s secret limit](https://docs.github.com/en/actions/reference/security/secrets).

For the Common Workflow, prepare a local JSON file outside your checkout that maps each
bundle ID declared in `embedded_targets` to its own
base64 App Store profile, including the [Watch companion and its extensions](build-files-and-extensions.md#sign-a-watch-companion).
Create one profile per target in the Apple Developer
portal exactly as for `IOS_PROFILE_BASE64`, choosing the target's bundle ID, such as a
widget's `com.example.app.Widget` or a notification service's
`com.example.app.Notification`, and the same Apple Distribution certificate.

```sh
gh secret set IOS_EMBEDDED_PROFILES --env ios-delivery < profiles.json
```

For a composite action called directly by a job with environment access, you can also
store individual profiles and assemble the JSON within that job.

```sh
base64 < Widget.mobileprovision | tr -d '\n' | gh secret set IOS_WIDGET_PROFILE_BASE64 --env ios-delivery
base64 < Notification.mobileprovision | tr -d '\n' | gh secret set IOS_NOTIFICATION_PROFILE_BASE64 --env ios-delivery
```

For explicit signing in a job with environment access, pass the object as `embedded-profiles` to the
`reconcile` action in `check-signing.yml`, so **Check signing** checks it too:

```yaml
embedded-profiles: >-
  {"com.example.app.Widget":"${{ secrets.IOS_WIDGET_PROFILE_BASE64 }}",
  "com.example.app.Notification":"${{ secrets.IOS_NOTIFICATION_PROFILE_BASE64 }}"}
```

Package reports an empty entry by its bundle ID, such as
``✗ Package: `ios-delivery` environment is missing `IOS_EMBEDDED_PROFILES` entry `com.example.app.Widget`.``

## Switches

Two repository variables, not secrets, turn delivery on and off. Each must be exactly `true`
or `false`; anything else fails the jobs that read it with an owner action.

| Variable | Off means |
| --- | --- |
| `IOS_DELIVERY_ENABLED` | Package and Deploy internal are skipped. |
| `IOS_APPSTORE_ENABLED` | App Store release and rollout do nothing. |

```sh
gh variable set IOS_DELIVERY_ENABLED --body true
gh variable set IOS_APPSTORE_ENABLED --body false
```
