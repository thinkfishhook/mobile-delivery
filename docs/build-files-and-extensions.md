# Build files and app extensions

## Supply a file to the archive

Some files belong in the app but not in Git, such as Firebase's `GoogleService-Info.plist` or
a release-only `.xcconfig`. Package writes each one into the archive's temporary worktree
before it builds, and removes it afterwards.

1. **Commit the Xcode reference, not the file.** Keep the file's entry in the target's
   **Copy Bundle Resources** (or wherever the build reads it), and add the file's path to
   `.gitignore`.
2. **Declare it** in `.github/delivery.json`, relative to the repository root:

    ```json
    "build_files": [
      { "input": "SDK_PLIST", "path": "App/Resources/GoogleService-Info.plist", "encoding": "base64" }
    ]
    ```

    `input` is the name you'll use in the caller. Use an unused path with ordinary directory
    parents. `base64` is the only encoding.

3. **Store the file** as its own secret in `ios-delivery`:

    ```bash
    base64 < GoogleService-Info.plist | tr -d '\n' | gh secret set SDK_PLIST_BASE64 --env ios-delivery
    ```

4. **Pass it from the caller**, one property per declared input:

    === "Common Workflow"

        ```yaml
        secrets:
          # …the named delivery secrets
          IOS_BUILD_FILES: '{"SDK_PLIST":"${{ secrets.SDK_PLIST_BASE64 }}"}'
        ```

    === "Split workflows"

        Add under `with:` on both the `ci` and `testflight-deploy` steps:

        ```yaml
        build-files: |
          {"SDK_PLIST":"${{ secrets.SDK_PLIST_BASE64 }}"}
        ```

Package checks that every declared input has a value before it reserves a build number:

```text
✗ Package: `ios-delivery` environment is missing `IOS_BUILD_FILES` entry `SDK_PLIST`.
```

### What stays private

- **A file copied into the app is readable by anyone with the IPA.** Put client SDK
  configuration there, never a server credential.
- **A build-time-only file** should be excluded from target resources, and kept out of
  generated products and evidence.
- **Archive output stays private.** With build files declared, the archive's output goes to a
  private temporary file that is never kept, so a build script can't copy a file's contents into
  a log. A failed archive reports up to ten of Xcode's `error:` lines, such as a missing shared
  scheme, but withholds any line containing 10 or more characters of a file's value.
- **Verification uses its own fixtures.** Stage commands never receive these files. Keep file
  inputs separate from `build_environment`, whose values verification commands can read.

## Sign an embedded extension

A widget, notification service or other app extension needs its own App Store provisioning
profile, signed with the same Apple Distribution identity as the host app.

1. **List each extension** in the host's `ios` object in `.github/delivery.json`, with its Xcode
   target name and bundle ID:

    ```json
    "embedded_targets": [
      { "target": "WidgetExtension", "bundle_id": "com.example.app.Widget" }
    ]
    ```

    Both targets must belong to the configured project, and the archive scheme must embed the
    extension in the host's `PlugIns` directory.

2. **Create a profile** for each extension's bundle ID in the Apple Developer portal, exactly as
   for the host's profile. See [`IOS_EMBEDDED_PROFILES`](credentials.md#ios_embedded_profiles).

3. **Use [profile discovery](provisioning.md)** for the host and all embedded targets. The
   team key reads the profiles from Apple. Skip to step 6 unless you need explicit profiles.

4. **For explicit signing only**, store the host and embedded profiles. A composite step
   in a job with environment access can use individual secrets.

    ```bash
    base64 < Widget.mobileprovision | tr -d '\n' | gh secret set IOS_WIDGET_PROFILE_BASE64 --env ios-delivery
    ```

5. **Pass a JSON object** that maps each bundle ID to its profile:

    === "Common Workflow"

        Pass the full JSON object through a matching `IOS_EMBEDDED_PROFILES` environment
        secret in both the reusable caller and Check signing. The calling job cannot declare
        an environment to assemble separate environment secrets. In `common-workflow.yml`

        ```yaml
        secrets:
          # …the named delivery secrets
          IOS_PROFILE_BASE64: ${{ secrets.IOS_PROFILE_BASE64 }}
          IOS_EMBEDDED_PROFILES: ${{ secrets.IOS_EMBEDDED_PROFILES }}
        ```

        And in `check-signing.yml`, under the `reconcile` step's `with:`:

        ```yaml
        provisioning-profile: ${{ secrets.IOS_PROFILE_BASE64 }}
        embedded-profiles: ${{ secrets.IOS_EMBEDDED_PROFILES }}
        ```

    === "Split workflows"

        Add under `with:` on the `ci`, `testflight-deploy` and `reconcile` steps:

        ```yaml
        provisioning-profile: ${{ secrets.IOS_PROFILE_BASE64 }}
        embedded-profiles: ${{ secrets.IOS_EMBEDDED_PROFILES }}
        ```

6. **Check the profiles** without building:

    ```bash
    gh workflow run check-signing.yml -f operation=verify-signing
    ```

To check archive and export on your Mac with an existing identity, see
[Archive locally](local-archive.md#apps-with-embedded-extensions).

## Sign a Watch companion

Use the phone app's archive scheme. Keep the [single-target Watch app](https://developer.apple.com/documentation/technotes/tn3157-updating-your-watchos-project-for-swiftui-and-widgetkit)
inside the phone app and the complication inside the Watch app. Declare each target in
the same Xcode project and add it to `ios.embedded_targets`.

```json
[
  { "target": "Widget", "bundle_id": "com.example.app.Widget" },
  { "target": "Watch", "bundle_id": "com.example.app.watch", "kind": "watch_app" },
  { "target": "Face", "bundle_id": "com.example.app.watch.face", "kind": "watch_extension" }
]
```

The default `extension` goes in the phone's `PlugIns`. One optional `watch_app` goes in
`Watch/*.app` and must identify the phone in `WKCompanionAppBundleIdentifier`. Each
`watch_extension` goes in that companion's `PlugIns`. Prefix the Watch bundle ID with
the phone's ID and each Watch extension's ID with the companion's ID, separated by a dot.

Register a separate profile for every embedded target in Apple Developer. Discovery reads all of them.
With explicit signing, supply each embedded profile in `IOS_EMBEDDED_PROFILES` as above.
The engine checks the location, identifier, version, build, signing identity, signing
entitlements and profile of every declared product in both the archive and the exported IPA.

## Restrict a build to internal testers

By default a TestFlight build can later go to external testers or the App Store. To restrict
every build permanently to internal testers, set this in `.github/delivery.json`:

```json
"testflight_internal_only": true
```

Xcode applies the restriction at export, and Apple labels the processed build **Internal**.
App Store preflight and promotion skip internal-only builds, though an earlier eligible build
can still be chosen. To make a new public candidate, remove the setting or set it to `false`
before the next build.

A rerun reuses the sealed IPA. If you change the setting while a package is pending, restore
its original value to resume that package, or let a new commit build for the new audience.
See Apple's
[internal testing guide](https://developer.apple.com/help/app-store-connect/test-a-beta-version/add-internal-testers/).
