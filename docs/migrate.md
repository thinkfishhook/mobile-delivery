# Move from split workflows

An app on the split workflows runs `ci.yml`, which verifies and packages in one job, then
`testflight-deploy.yml`, which uploads afterwards. The Common Workflow does both, in named
stages, in one run per commit. This page moves an app across in one pull request.

## What changes

| | Split workflows | Common Workflow |
| --- | --- | --- |
| UI tests | In `ci.yml`, on every integration push | In the Acceptance stage, newest commit only |
| Pull request checks | `pr-checks.yml` | The same workflow's Signoff and Commit stage |
| Build numbers | Three-part sequence, or `<count>.<attempt>` with `build_numbering` | Always `<count>.<attempt>` |
| Credentials | Environment or repository secrets | The `ios-delivery` environment only |
| Signoff | Not used | A signed-off commit skips its Commit stage in Actions |
| Failure issues | CI opens red-streak issues | Package and Deploy internal open issues; red stages don't |

## Check that the app can move

- **No `build_environment` values.** Stage commands would need them, and stage jobs take no
  secrets. `callerChecks` refuses a Common Workflow caller for an app that declares them. Such an
  app stays on the split workflows for now.
- **A plan with environments.** On GitHub Free, a private repository can't use the Common Workflow;
  see [Private repositories on GitHub Free](private-repository-secrets.md).
- **Credentials in `ios-delivery`.** Move any repository secrets into the environment and limit it to
  the delivery branch. See [Delivery credentials](credentials.md).

## Move

1. **Let the old runs finish.** Wait until no `ci.yml` or `testflight-deploy.yml` run is queued or in
   progress.
2. **In one pull request:**
    - add the [Common Workflow caller](https://github.com/thinkfishhook/mobile-delivery/blob/trunk/examples/common-workflow/.github/workflows/common-workflow.yml);
    - split `verification` in `.github/delivery.json` into `stages`, with UI tests in `acceptance`
      ([delivery.json](configuration.md#verification));
    - delete `ci.yml` and `pr-checks.yml`. Two producers on the same push would run the UI tests
      twice and reserve two build numbers;
    - delete `testflight-deploy.yml`, or keep it for manual branch deployments (below);
    - replace the `verify-signing` and `app-store-preflight` operations in `reconcile.yml` with the
      example's `check-signing.yml`;
    - remove `build_numbering` from `.github/delivery.json`, unless it says `commit_count`.
3. **Pin everything to one SHA.** The Common Workflow and every mobile-delivery action use the same
   full commit SHA. Then run `mobile-delivery callerChecks` from the app checkout.
4. **Turn delivery off, merge, and watch.** With `IOS_DELIVERY_ENABLED=false`, the run shows the
   stages and skips Package and Deploy internal.
5. **Turn delivery on.** The next push shows the Commit stage, Acceptance stage, Package and Deploy
   internal in one run.
6. **Update the branch rules** to require `Common Workflow / Signoff` and
   `Common Workflow / Commit stage` instead of the old checks. See
   [Protect the delivery branch](integrate.md#protect-the-delivery-branch).

`reconcile.yml`, `app-store-release.yml` and `app-store-rollout.yml` keep working, apart from the
operations that moved to `check-signing.yml`.

## Keep TestFlight Deploy for manual deployments

`testflight-deploy.yml` can stay, as a button that builds and uploads a branch you pick, without
tests. Make it manual-only:

- remove its `workflow_run` trigger, the job `if:` that reads it, and the `ci-workflow` input;
- keep `workflow_dispatch`;
- keep the name `TestFlight Deploy`, so failure reports find it.

A manual deployment uses the `ios-delivery` environment. If that environment is limited to the
delivery branch, GitHub refuses to deploy any other branch.

## Build numbers carry on

The reservation ledger is shared. Common Workflow packages are recorded under the caller workflow
next to earlier `ci.yml` records. Earlier three-part builds such as `198.1.4` sort below
`<count>.<attempt>` numbers such as `536.1`, so the move needs no new marketing version.

Package refuses to start if a build of the current marketing version already sorts above
`<count>.1`, and names that build.
