# mobile-delivery

Trunk-based continuous delivery for native iOS apps, through one shared GitHub Actions workflow.

Each push to an app's delivery branch goes through named stages: **Signoff**, the **Commit stage**,
the **Acceptance stage**, **Package** and **Deploy internal**. The newest commit that passes every
stage reaches TestFlight internal testing, numbered `<commit count>.<attempt>` and recorded by a tag.
A scheduled workflow reconciles TestFlight with those records, and a weekly workflow can promote the
newest eligible build to the App Store.

```mermaid
flowchart LR
  change([Change]) --> signoff[Signoff] --> commit[Commit stage]
  commit -->|delivery branch| acceptance[Acceptance stage] --> package[Package] --> deploy[Deploy internal]
  deploy --> testflight([TestFlight internal])
```

Apps call it with one pinned line:

```yaml
jobs:
  common-workflow:
    name: Common Workflow
    permissions: { contents: write, actions: read, checks: read, issues: write, statuses: read }
    uses: thinkfishhook/mobile-delivery/.github/workflows/common-workflow.yml@FULL_RELEASE_SHA
    with:
      branch: main
      runner: '["self-hosted", "macOS"]'
      delivery-enabled: ${{ vars.IOS_DELIVERY_ENABLED }}
    secrets: # each delivery secret, by name
```

mobile-delivery is built by Fish Hook, LLC for its own apps, and it is opinionated on purpose:
every app delivers the same way, and one pin bump upgrades them all.

## Documentation

The documentation site is built from [`docs/`](docs/index.md).

- **Understand:** [Why mobile-delivery](docs/why.md) · [How a change ships](docs/how-it-works.md) ·
  [Glossary](docs/glossary.md) · [Decisions](docs/decisions.md)
- **Set up an app:** [Adopt the Common Workflow](docs/adopt.md) ·
  [Delivery credentials](docs/credentials.md) ·
  [Build files and app extensions](docs/build-files-and-extensions.md) ·
  [Release to the App Store](docs/app-store.md) · [Move from split workflows](docs/migrate.md)
- **Work day to day:** [Integrate a change](docs/integrate.md) ·
  [Keep the test gate strict](docs/quarantine.md) · [When something is red](docs/when-red.md) ·
  [Run the runners](docs/runners.md)
- **Reference:** [Common Workflow](docs/common-workflow.md) · [delivery.json](docs/configuration.md) ·
  [Command line](docs/cli.md) · [Actions and workflows](docs/actions.md) ·
  [Builds, receipts and records](docs/records.md) · [Versions and upgrades](docs/upgrade.md) ·
  [Changelog](CHANGELOG.md)
- **Project:** [Roadmap](docs/roadmap.md) · [Code review](docs/review.md) ·
  [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md)
