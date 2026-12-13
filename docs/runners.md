# Run the runners

Fish Hook runs every job on its own Macs. This page covers what a runner needs, how Xcode is
chosen, and how mobile-delivery keeps a runner nobody is logged in to from getting stuck.

## What a runner needs

- **GitHub Actions runner 2.334.0 or newer.** The shared jobs check out mobile-delivery at the
  called commit through `job.workflow_sha`.
- **Git, the GitHub CLI and Python 3.**
- **The Xcode your app pins**, installed under `/Applications`, plus the simulator runtimes and
  devices your tests name.
- **Access to the repository**, through its runner group.

The jobs install the JDK and the App Store Connect CLI (`asc`) they need. You don't install
either.

## Choosing runners

The Common Workflow takes JSON `runs-on` values:

| Input | Runs | Default |
| --- | --- | --- |
| `runner` | The Commit stage when not signed off, and every job below that has no runner of its own | Required |
| `light-runner` | Signoff, a signed-off Commit stage and the two reporters, which run no app checks | `"ubuntu-latest"` |
| `acceptance-runner` | The Acceptance stage | `runner` |
| `package-runner` | Package and Deploy internal | `runner` |

Each is a label (`"macos-26"`), a list of labels (`'["self-hosted", "macOS", "ARM64"]'`) or a
group (`'{"group": "ios", "labels": ["ARM64"]}'`). To keep every job off GitHub-hosted runners,
set `light-runner` to self-hosted labels too. Those quick jobs then queue behind app checks on
a busy runner.

## Xcode

Every stage uses the Xcode named by `xcode` in `.github/delivery.json`.

- **In Actions**, the selection step finds a matching install and selects it for the job,
  without changing the machine-wide selection.
- **On your Mac**, `stage` and `signoff` use the default Xcode if it matches. Otherwise they
  use a matching install under `/Applications`, such as `Xcode_26.6.app`, and say so:
  `Using Xcode 26.6 at /Applications/Xcode_26.6.app; the default is Xcode 27.2.`
- **If no install matches**, the command stops, names the installed versions, and says to
  install `/Applications/Xcode_<version>.app` or change `xcode`.

Install several Xcode versions side by side under versioned names (`Xcode_26.6.app`) so apps
that pin different versions can share a runner. Don't change the machine-wide selection from a
job.

## Package plugins and macros

Xcode refuses a Swift package build plugin or macro whose fingerprint changed, such as after a
SwiftLint plugin update, until someone approves it on that Mac. Nobody is there to approve it
on a runner. So these always get `-skipPackagePluginValidation -skipMacroValidation`:

- Package's archive;
- every stage command that runs `xcodebuild`, directly or through `env` or `xcrun`;
- every stage command that runs a script listed in the stage's
  [`xcodebuild_wrappers`](quarantine.md#commands-that-wrap-xcodebuild), which must pass them on.

Any other script that runs `xcodebuild` must pass both flags itself. `Package.resolved` still
pins each package's exact version, so review a dependency bump in its commit.

## Disk space

Each stage builds in a fresh snapshot of the commit, so each run would otherwise leave a new
DerivedData folder behind, about 3 GB per Acceptance stage on a typical app. On a self-hosted
runner, Acceptance and Package end by removing:

- the workspace's `build` directory, after the evidence is kept;
- the DerivedData folders built from that checkout, or from a stage snapshot that no longer
  exists.

They look where Xcode's `IDECustomDerivedDataLocation` setting points, otherwise under
`~/Library/Developer/Xcode/DerivedData`. Other workspaces, running jobs and Xcode's shared
caches stay. Local `signoff` cleans up its own snapshot the same way. The next Acceptance stage
builds from scratch.

Every stage run warns, as an annotation and in its summary, when the runner has less than
20 GB free. A full disk fails with the headline `Runner <name> needs attention`.

## Shared Macs

Package installs a signing identity in a temporary keychain and a provisioning profile, under
the per-user lock `~/.mobile-delivery/signing.lock`. Leave that file in place. Run tools that
don't take the lock, such as other signing automation, under a separate macOS user.

## Runner problems

A failure that comes from the Mac reads `Runner <name> needs attention: <cause> (<n> GB free)`:

| Cause | What to do |
| --- | --- |
| The simulator could not launch the test runner, so no tests ran | Re-run the job. If it happens again, reboot the runner or reset its simulators with `xcrun simctl shutdown all && xcrun simctl erase all`. |
| Out of disk space | Free space on the runner, then re-run. |

These failures never open a red-streak issue.
