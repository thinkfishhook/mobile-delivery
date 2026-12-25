# Delivery from a private GitHub Free repository

!!! note "Split workflows only"
    The Common Workflow needs the `ios-delivery` environment, which GitHub Free doesn't offer
    private repositories. On GitHub Free, a private app uses the split workflows with repository
    secrets, as this page describes. GitHub Team or higher removes the limit.

Use repository Actions secrets when the private app repository cannot use GitHub
environments. The default quickstart uses the `ios-delivery` environment on plans
that support it. GitHub documents plan availability in its
[environment prerequisites](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments#prerequisites).

Repository secrets lack environment approvals, deployment branch rules, and
per-environment isolation. Any workflow that can reference a repository secret
can bind it. Trust everyone who can push workflow changes or modify code executed
on privileged refs, including same-repository contributors. A job condition in a
workflow they can edit cannot enforce isolation from them. Use a separate signing
runner from PR verification, and review workflow and build-script changes before
they reach the trusted branch.

## Configure the callers

Start with the split quickstart workflows, using a shared action pin and matching
CLI revision that include repository-scope caller validation. In the examples
below, `main` is the trusted integration and default branch. Substitute your
actual branch throughout, including the action's `with.branch` and reporter's
`integration-branch`.

1. Remove the job-level `environment: { name: ios-delivery, deployment: false }`
   (or `environment: ios-delivery`) from the CI, TestFlight deployment, Reconcile deliveries,
   App Store release, and rollout jobs. Skip creating the environment. Keep the
   existing concurrency groups, permissions, SHA pins and explicit named
   `with:` bindings, such as `asc-private-key: ${{ secrets.ASC_PRIVATE_KEY }}`.
2. Keep signed CI on `push` with `branches: [main]`. Keep automatic TestFlight
   deployment on `workflow_run` for `workflows: [Continuous Integration]`,
   `types: [completed]`, `branches: [main]`. Leave `workflow_dispatch` enabled
   and replace the deployment job's `if` with the guard below. Manual preparation
   signs the selected ref, so the guard admits only the named trusted branch.
   Automatic deployment checks the upstream run's repository, branch, workflow
   and SHA before consuming its sealed artifact.

   ```yaml
   if: >-
     (github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/main') ||
     (github.event.workflow_run.event == 'push' && github.event.workflow_run.conclusion == 'success')
   ```

3. Add `if: github.ref == 'refs/heads/main'` to the reconcile, release and
   rollout jobs. Keep their existing dispatch or schedule triggers. For a legacy
   TestFlight caller, keep its push branch filter and apply this same job guard.
4. Keep the separate `pull_request` checks on read-only permissions and an
   isolated runner. Leave delivery secret bindings out of every PR and reporting
   job. Do not use `pull_request_target` to run app code. Run `mobile-delivery
   callerChecks` from the app root to check the installed callers.

The [Common Workflow](common-workflow.md#credentials) does not use repository secrets:
its Package and Deploy internal jobs always read the `ios-delivery` environment, which
needs a plan with environments for private repositories. Reconcile deliveries, release and rollout
callers keep the steps above.

CI preparation can use App Store Connect and signing credentials. Manual TestFlight
preparation uses the same inputs, while the upload phase uses App Store Connect and
the receipt token. Reconcile deliveries uses the credentials required by its selected
operation, including signing inputs for `verify-signing`. App Store release uses
App Store Connect and receipt access, and rollout uses App Store Connect. Keep the
example's individual bindings; avoid job-wide secret environments and bulk secret forwarding.

## Set and verify the credentials

Set `repo` to the private app repository. Start with both delivery switches off.
Use the same commands to rotate individual credentials later.

```sh
repo=OWNER/REPO
gh variable set IOS_DELIVERY_ENABLED --repo "$repo" --body false
gh variable set IOS_APPSTORE_ENABLED --repo "$repo" --body false
gh secret set ASC_KEY_ID --repo "$repo"
gh secret set ASC_ISSUER_ID --repo "$repo"
gh secret set ASC_PRIVATE_KEY --repo "$repo" < AuthKey.p8
base64 < distribution.p12 | tr -d '\n' | gh secret set IOS_DISTRIBUTION_P12_BASE64 --repo "$repo"
gh secret set IOS_DISTRIBUTION_P12_PASSWORD --repo "$repo"
# Only when using explicit profiles instead of discovery
base64 < App.mobileprovision | tr -d '\n' | gh secret set IOS_PROFILE_BASE64 --repo "$repo"
gh secret set IOS_RECEIPT_TOKEN --repo "$repo"
```

Give the receipt token Contents and Workflows read/write access on this app
repository. Apply the same repository scope to optional widget profiles or SDK
file secrets. If you use the CLI's `bootstrap` helper, run it from the app checkout
with its usual file arguments plus `--secret-scope repository`. It configures the
six Apple/signing secrets; set the receipt token separately. Omitting the flag
continues to select `--env ios-delivery`.

Verify a PR and an integration push with delivery disabled. Run the Reconcile deliveries
diagnostic and wait for success before enabling TestFlight preparation:

```sh
gh workflow run reconcile.yml --repo "$repo" --ref main -f operation=verify-signing
# After verify-signing passes:
gh variable set IOS_DELIVERY_ENABLED --repo "$repo" --body true
```

Confirm the next trusted push verifies, prepares, and deploys its sealed IPA to the
internal group. Keep `IOS_APPSTORE_ENABLED=false` through initial manual release
setup. Dispatch `reconcile.yml` on the trusted branch with
`-f operation=app-store-preflight`, review the result and release settings,
then enable the App Store switch when ready. See
[Release to the App Store](app-store.md).
