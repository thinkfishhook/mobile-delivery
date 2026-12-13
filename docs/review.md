# Code review

mobile-delivery treats AI code review as advice, not a gate. Review is non-deterministic, so it
makes a poor gate and a good advisor. Nothing waits for a human or AI approval: required Actions
checks gate the merge.

There are three ways to get a review. The first is the recommended one.

## Review apps on pull requests

Install a vendor's GitHub App, such as Codex, Claude or CodeRabbit, on the app repository. When you
want a review, land the change through a [pull request](integrate.md#model-b-pull-request). The
app reviews it and comments inline, while auto-merge waits only for the required checks. A finding
that matters becomes a follow-up change.

mobile-delivery doesn't rebuild what these vendors already build.

## Local pre-push review

A Git pre-push hook that asks a model to rate the risk of the commits you're about to push. It can
block a push for a blast-radius or one-way-door concern. Contained, reversible changes are advisory,
even when rated high.

Install it with Node 22 or newer and an authenticated provider CLI, from a pinned mobile-delivery
checkout or the release zip's `share/review/cli.mjs`. Keep that path available while the hook is
installed; if it moves, every push fails.

```bash
node /absolute/path/to/share/review/cli.mjs install --provider=codex --model=CURRENT_MODEL
```

- Name a supported model explicitly. Codex can use its existing CLI login. For Claude, use
  `--provider=claude` and set `ANTHROPIC_API_KEY`.
- The installer keeps the hooks you already have, such as Beads' hooks, and runs them first.
- Run `install` again to update the path, or `uninstall` to restore the previous hooks.

If the hook blocks or can't finish a review, a person who has assessed the risk can accept that exact
review and push again:

```bash
node /absolute/path/to/share/review/cli.mjs accept EXACT_REVIEW_KEY "Why this risk is accepted"
```

The hook needs the remote base of the branch. For a new branch, create the topic ref on GitHub at the
current delivery-branch commit first. To give it context from a pinned dependency, fetch that
commit and add it to the local configuration:

```bash
git fetch --no-tags https://github.com/OWNER/DEPENDENCY FULL_COMMIT
git config --local --add mobile-delivery.reviewContextCommit FULL_COMMIT
```

## Hosted review

!!! warning "Under review"
    This optional action files every finding as an issue, which is close to the retired finding-issue
    prototype. Whether to keep it is an [open question](roadmap.md#open-questions).

The `ai-review` action reviews each push that lands on the delivery branch, through a provider's API,
in its own workflow, separate from delivery:

```yaml
name: AI Code Review
on:
  push: { branches: [main] }
jobs:
  review:
    runs-on: ubuntu-latest
    timeout-minutes: 20
    permissions: { contents: read, issues: write }
    concurrency: { group: mobile-delivery-ai-review, queue: max, cancel-in-progress: false }
    steps:
      - uses: thinkfishhook/mobile-delivery/ai-review@FULL_RELEASE_SHA
        with:
          branch: main
          provider: codex
          model: ${{ vars.AI_REVIEW_MODEL }}
          provider-api-key: ${{ secrets.OPENAI_API_KEY }}
```

For Claude, set `provider: claude` and pass `secrets.ANTHROPIC_API_KEY`. Bind the key as a repository
secret, directly to the input. Keep the shared queue, so concurrent runs update finding issues safely.
If provider access fails, restore it and rerun the review job.
