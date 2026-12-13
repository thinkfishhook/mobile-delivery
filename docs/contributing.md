# Contributing

mobile-delivery is a Kotlin engine (`src/main/kotlin`), composite actions (one directory each),
the Common Workflow (`.github/workflows/common-workflow.yml`), and a little Node and Python for the
review hook, the issue reporter and releases.

## Layers

Each layer has one job, so a change goes in exactly one place:

| Layer | Owns | Lives in |
| --- | --- | --- |
| Workflow | The job graph: which jobs run, in what order, on which runners, with which secrets | `.github/workflows/common-workflow.yml`, the examples |
| Composite actions | The mechanics: checkout, tool installs, passing inputs as environment variables | `<action>/action.yml` |
| Engine | Every decision: what passed, what to build, what to deliver, what to tell the owner | `src/main/kotlin/delivery` |

Engine commands are named after the domain (`stage commit`, `signoff`, `package prepare`,
`deploy internal`), and every option can also come from an environment variable, so a command
behaves the same on a Mac as in Actions.

## Principles for changes

- **Test first.** For a behavior change, write a failing test, make it pass with the smallest
  complete change, then refactor with the tests green.
- **Use the [Glossary](glossary.md)'s words** in messages, issues, names and docs. A new concept
  gets a glossary entry in the same change.
- **One headline per failure.** The first line says what failed and what to do, and fits on a
  phone. Lead with the fix when there's one; headlines keep only the first line, up to 300
  characters.
- **Name owner actions.** If only the owner can fix it, start with `Owner action:` and name exactly
  what to change, never a secret's value.
- **Fail closed, and loudly.** A check that can't decide stops the job with a reason. Silence never
  counts as success.
- **Neutral fixtures, synthetic credentials.** Never real keys, certificates or profiles.
- **Docs in the same change.** Update the affected page here and add a Changelog entry under
  Unreleased.

## Local checks

Use JDK 21, Node 22 or newer, Python 3 and the Gradle wrapper:

```bash
./gradlew check
bash internal/actionlint.sh
```

`./gradlew format` applies the Kotlin formatting. On macOS with Xcode 27.2 or newer,
`./gradlew checkXcodeProjectFormat` reads back the signing overlay natively.

To preview this site:

```bash
python3 -m venv .venv && .venv/bin/pip install mkdocs-material
.venv/bin/mkdocs serve
```

## Land a change

Follow the [Pull request workflow](pr-workflow.md): a short-lived `codex/` branch, a pull request
into `trunk` with rebase auto-merge, and the required checks. Keep the local pre-push hooks.

## Release a version

1. Add a dated section for the version to `CHANGELOG.md` and land it.
2. Check that the Check, Engine self-test and Composite self-test workflows passed on that exact
   commit.
3. Push the tag, such as `v2.0.0`. The Release workflow builds the command-line zip and its checksum,
   publishes the release with that version's Changelog section, and moves the major tag.

Published tags and assets are immutable.

Before renaming this repository, pause every caller's triggers: pinned workflows name it. Check each
caller workflow with `python3 internal/drain_check.py`, keep the triggers paused through the rename and
pin updates, and validate before restoring them.

## Report a vulnerability

Privately, as [Security](security.md) describes.
