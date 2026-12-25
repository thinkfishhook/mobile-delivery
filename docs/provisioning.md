# Provisioning profiles

**Product teams own the prerequisites for delivery. Apple holds the authoritative profiles.
Mobile Delivery reads and validates those profiles for each build.** A signing failure goes back
to the owner who can fix it. This is the [Fish Hook decision on provisioning](decisions.md#d25-read-profiles-from-apple).

## Who owns what?

| Owner | Responsibility |
| --- | --- |
| Product team | Declare each target and its bundle ID. Configure capabilities and App Groups. Create, renew, repair and revoke profiles in Apple Developer. |
| Fish Hook | Manage the distribution certificate, private key, team API access and protected delivery environment. Coordinate certificate rotation with product teams. |
| Apple | Issue the profiles and report their current state and App ID associations. |
| Mobile Delivery | Find one matching profile per target, validate the signing identity, sign the archive and record the profile UUIDs. Report missing or ambiguous inputs to the owner. |

A useful test for future automation is whether an operation would change the prerequisites of
another build. Reading a current profile is part of packaging. Registering a device, adding a
capability, issuing a new certificate or replacing a profile changes the team's signing setup.
Keep those operations under separate, explicit owner control. The delivery engine never performs
them during discovery.

## Set up automatic discovery

1. In Apple Developer, configure each App ID and its capabilities. Create one manually managed
   App Store Connect profile for each signed bundle using the same distribution certificate.
   A phone app with a phone widget, a Watch companion and a complication needs four profiles.
   Additional widget families in an existing extension share that extension's profile.
2. Declare the host and [embedded targets](build-files-and-extensions.md#sign-a-watch-companion)
   in `.github/delivery.json`. Set `"profile_source": "discover"` inside `ios` to require
   discovery. This makes an unexpected explicit profile input a configuration error.
3. Store the [team key, distribution identity and receipt token](credentials.md) in
   `ios-delivery`. Limit this environment to the delivery branch. The team key must be
   able to read Certificates, Identifiers & Profiles. Pass the three `ASC_*` inputs to both
   Package and Check signing. Leave both profile inputs out of the workflows.
4. With delivery disabled, run Check signing on the delivery branch. This reads Apple and
   tests the identity in a temporary keychain without building or uploading.

```sh
gh workflow run check-signing.yml --ref main
```

If your caller has an operation picker, add `-f operation=verify-signing`. Check the bundle IDs
and UUIDs in the run before enabling delivery. [Adoption](adopt.md) covers the remaining stages.

## How selection works

Check signing and Package use the same selector. The pinned `asc` CLI lists App IDs and their
linked profiles with pagination. The engine matches each identifier exactly, even if Apple's
search also returns other IDs with the same prefix.

For each target it considers active `IOS_APP_STORE` profiles. It decodes the signed profile,
checks its expiry, team, application identifier and distribution entitlements, and compares its
signing certificates with the identities in the supplied P12. Device lists, development
debugging, enterprise distribution and Xcode-managed profiles are ineligible. All targets must
share one valid distribution identity.

Each target needs exactly one match. A newer creation date cannot break a tie. An unreadable
candidate stops selection. Discovery has no fallback to cached, local or explicitly supplied
files. The team key reaches the Apple CLI only for the operations that need it and stays out of
Xcode build scripts.

Package resolves the profiles again when signing. The diagnostic does not reserve a selection.
Xcode checks the target's actual capabilities at archive time, so Check signing can pass before
a changed capability fails Package. The engine checks embedded products again at export.
Temporary profile files are removed and previous profile installations restored after signing.
The sealed package records the bundle ID to UUID mapping in `manifest.json` under
`profile_uuids`. A rerun that reuses a sealed package retains its original evidence.

## Resolve an owner action

| Symptom | Owner's next step |
| --- | --- |
| Missing App ID or access denied | Check the configured identifier, team and API access. |
| No matching profile | Check the App ID, profile type, expiration date and selected distribution certificate. Renew or regenerate the profile in Apple Developer as needed. |
| Multiple matches | Resolve the overlap in Apple Developer after checking other consumers, or select a complete explicit set. |
| Xcode reports a missing capability | Correct the App ID and regenerate its profile. For example, enabling HealthKit background delivery on the app also requires an updated host profile. |
| Certificate rotation | Coordinate the P12 replacement and profile updates for every target. Run Check signing before resuming uploads. |

After correcting the prerequisite, rerun Check signing and retry Package. A new push is
necessary when the delivery configuration or source changed.

## Keep explicit profiles

Use `"profile_source": "explicit"` in `ios` to require supplied profiles even if every
profile secret is missing. Pass `IOS_PROFILE_BASE64` for the host and
`IOS_EMBEDDED_PROFILES` for every declared embedded target. The latter is a JSON object
keyed by bundle ID with each profile encoded as base64. The corresponding composite inputs
are `provisioning-profile` and `embedded-profiles`. See [the credential formats](credentials.md#ios_profile_base64).

Explicit Check signing needs the P12 and profiles only. Other Apple operations such as
upload still need the team key. [Local archives](local-archive.md) continue to use the files
you select on the command line.

For compatibility, omitting `profile_source` means that either nonempty profile input selects
explicit mode for the entire build. Both inputs empty selects discovery. Partial sets, invalid
base64 and expired supplied profiles fail instead of triggering an Apple lookup.

## Move an existing app

Update all pins together. Remove the two profile bindings from the Common Workflow caller and
Check signing, add the team key bindings to Check signing, and set `profile_source` to
`discover`. Split workflow users remove both profile inputs from each signing action. Keep the
old files available for rollback until the new signed export succeeds. Retire obsolete secrets
after confirming no other caller references them.
