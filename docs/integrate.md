# Integrate a change

A change reaches the delivery branch in one of two ways, chosen per change:

- **Model A, push.** You sign off a commit and push it straight to the delivery branch.
- **Model B, pull request.** You open a short-lived pull request. It rebase-merges itself
  once its checks pass. Choose this when you want an AI review, or when someone else, such
  as Dependabot or a cloud agent, made the change.

Both end the same way: a straight line of commits on the delivery branch, each run through
the Common Workflow.

## Sign off

```bash
mobile-delivery signoff
```

`signoff` runs the Commit stage on a clean snapshot of `HEAD`, with the Xcode your app pins,
and posts a successful `signoff` status on that commit. In Actions, that commit's Commit
stage then passes on the light runner in seconds.

Rules worth knowing:

- **GitHub must already have the commit.** It records statuses only for commits it has, so
  push the commit to a topic branch first. `signoff` refuses a commit GitHub doesn't know.
- **Uncommitted files never count.** The stage runs on a snapshot of the commit, not your
  working tree.
- **A rebase makes new commits**, and new commits have no signoff. That is by design: a
  rebased commit is untested until something tests it.
- **No signoff is fine.** A commit without one runs its Commit stage on your runner. This
  covers Dependabot updates, pushes that skipped hooks and GitHub rebases.

To see whether a commit is signed off:

```bash
mobile-delivery signoff check --sha <commit>
```

The status context is `signoff`, the same as
[gh-signoff](https://github.com/basecamp/gh-signoff), so either tool counts.

## Model A: push

Sign off before the push that runs the Common Workflow:

```bash
git push origin HEAD:refs/heads/signoff/$(git rev-parse --short HEAD)
mobile-delivery signoff
git push origin HEAD:main
git push origin --delete signoff/$(git rev-parse --short HEAD)
```

The temporary branch exists only so GitHub has the commit before the status is posted.
Pushing a topic branch with no open pull request doesn't run the Common Workflow.

## Model B: pull request

Push the branch, sign off, then open the pull request with rebase auto-merge:

```bash
git push -u origin my-change
mobile-delivery signoff
gh pr create --base main --title "Describe the change" --body-file pr.md
gh pr merge --auto --rebase --match-head-commit "$(git rev-parse HEAD)"
```

`--match-head-commit` makes sure auto-merge applies to the commit you checked, not to one
pushed after it. The **Enable auto-merge** button in GitHub does the same, without that
check. Mark a draft ready for review first.

What happens next:

1. The pull request runs Signoff and the Commit stage. It doesn't run the Acceptance stage.
2. Once both checks pass, GitHub replays the commits onto the current delivery branch,
   merges them and deletes the branch. The branch need not be up to date.
3. The rebased commits are new commits with no signoff, so the push runs the whole Common
   Workflow on them, Commit stage included. Only that run delivers.

If you update an open pull request, its Commit stage may start before your signoff. Let it
run, or re-run the workflow after signing off. **Update branch** with rebase also makes a
new head with no signoff; its Commit stage runs in full.

A pull request that conflicts with the delivery branch stays open with auto-merge on.
Rebase it, push with `--force-with-lease`, and turn auto-merge on again for the new head.

Pull requests from forks never run on your runners. A maintainer can review one, then sign
it off.

!!! note "UI tests run after the merge"
    Pull requests run only the Commit stage, so a UI regression shows up on the delivery
    branch, in the Acceptance stage. That's the price of a fast merge gate; see
    [Decisions](decisions.md#d2-fast-checks-gate-integration-slow-checks-gate-promotion).
    If several pull requests touch the same screens, merge them one at a time.

## Protect the delivery branch

Use these repository settings:

- **Merge methods:** allow rebase merging only.
- **Allow auto-merge:** on.
- **Automatically delete head branches:** on.

Then add two rulesets for the delivery branch:

| Ruleset | Rules | Bypass |
| --- | --- | --- |
| History | Block deletion and force pushes. Require linear history. | None |
| Checks | Require the checks `Common Workflow / Signoff` and `Common Workflow / Commit stage`, from GitHub Actions. Leave **Require branches to be up to date** off. | Repository admin, always |

Why these choices:

- **Up to date stays off** because GitHub's rebase merge replays the pull request onto the
  current branch, and the push that follows runs every stage before anything is delivered.
  Pull requests then merge without a manual rebase.
- **The admin bypass** lets a Model A push land without waiting for checks. The push then
  runs the Commit stage, which a signed-off commit passes in seconds. Auto-merge never uses
  the bypass, so pull requests still wait for their checks. Drop the bypass if you never
  push directly.
- **Don't require the `signoff` commit status.** That status is different from the
  `Common Workflow / Signoff` check. A required status would make a rebased or Dependabot
  pull request wait for a signoff nobody runs.

The cost of the bypass: an admin can push an unsigned or failing commit. Its Commit stage
then runs on your runner and stops Package for that commit, but the branch stays red until
a fix lands.

## Dependabot

Dependabot opens pull requests like any other change (Model B), and nobody signs them off,
so their Commit stage runs on your runner. Group the mobile-delivery pins so one pull request
updates every workflow at once:

```yaml
updates:
  - package-ecosystem: github-actions
    directory: /
    schedule: { interval: weekly }
    groups:
      mobile-delivery:
        patterns: ["thinkfishhook/mobile-delivery*"]
```

Review a mobile-delivery update against the [Changelog](changelog.md) before it merges.
