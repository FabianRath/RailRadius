---
name: release
description: Release RailRadius to the live server, railradius.de (dev into main, then the deploy and the abuse probe), deploy new data, ship an urgent fix, or roll back. Use whenever the user asks to release, deploy, go live, ship or publish to production, update the live site, server or its data, bring dev into main, hotfix main, or undo a deploy. Not for ordinary commits or pull requests into dev; those are /commit.
---

# Release

`docs/HOSTING.md` → Deploying and Releasing is the reference; read both sections first. They win where this file differs.

## Rules

- Only when the user asked for it. Finishing a task is never a reason to release.
- Two stops need the user's yes: before the merge into `main` (step 3) and before the deploy (step 5). A yes to one is not a yes to the other, unless the user said so.
- A failed command, a red check or a git error means stop: show the output, propose a fix, wait. The swap script rolls back by itself when the app does not come up healthy.
- Never squash `dev` into `main`. Never work around `deploy.sh` refusing something.

## 1. What would go live

```
git fetch origin
git log --oneline --no-merges origin/main..origin/dev
git diff --stat origin/main...origin/dev
git diff --stat origin/main...origin/dev -- deploy scripts/provision.sh scripts/deploy-swap.sh scripts/lib/work-lock.sh
scripts/deploy.sh status
```

Run `status` in the checkout whose `backend/data/` holds the real data; a fresh worktree has none and would report everything as differing.

Tell the user:
- the changes in plain words, grouped, with issue numbers
- which parts to deploy: `jar`, `frontend`, `data` (map lines and names), `store` (the timetables). A data file that differs only because it was rebuilt locally stays out unless the user wants it. When the store's format changed, `jar` and `store` go in the same deploy. When the page's calls to the server or the browser file's format changed, `jar` and `frontend` do: with only one of them, no reload helps a visitor whose searches fail. Otherwise `store` stays out: the server builds a newer one itself every week (HOSTING.md → Data refresh).
- whether the server itself changes (the third command prints something): then step 4 applies
- whether anything changes what visitor data reaches or leaves the server (CLAUDE.md → Personal data). If so, stop until the privacy policy and the AVV are settled.

## 2. Try it

Run `dev` once from a checkout of `origin/dev` with `/run-dev`. When the store or the search changed, full data is the better test: ask the user before starting it.

## 3. Pull request into main

`gh pr create --base main --head dev`, with the list from step 1 as its description. **Ask for the yes to merge.** After it, `gh pr merge <n> --merge --auto` merges once `test` is green.

The merge starts a second run of the tests, on `main` (its last check is named `test-branch`). Don't wait for it: `deploy.sh jar` downloads the engine's Linux library from the run of `dev`'s push when that passed with the same files (#427). Only when it says "no passed tests run", as after an urgent fix, does it need `main`'s run. Don't poll then: check once, and if it still runs, tell the user you continue when it is done.

## 4. Only when the server itself changes

The user takes an offline snapshot in netcup's panel (HOSTING.md → Server backup), then `provision.sh` is rerun on the server. Ask the user to do both, and continue when they confirm.

## 5. Deploy

**Ask for the yes to deploy**, naming the parts and that the site shows its maintenance page for a few seconds. Then, from a worktree of its own, as other sessions switch the shared checkout's branch:

```
git fetch origin
git worktree add --detach ../rr-release origin/main
cd ../rr-release
scripts/deploy.sh <jar|frontend|data|store|all>
```

Check that `HEAD` there is the merge commit of step 3. For `data` and `store`, first copy the files that `deploy.sh` lists in `data_files`, each with its `.build.json`, and for a store its `moved-stations.tsv` (`docs/HOSTING.md` → Deploying, Old station IDs), into the worktree's `backend/data/`.

## 6. Check and clean up

1. `RAILRADIUS_URL=https://railradius.de scripts/probe.sh --public` must end with `0 failed`.
2. `curl -s https://railradius.de/api/health` says `UP`.
3. After a data deploy, copy the deployed data files and their build info to `backend/data/deployed/` of the main checkout: that copy is the way back to a good store.
4. After a deploy that brought a store, `ssh railradius sudo railradius-refresh run`: the server's own zips may be newer than the ones this store was built from. Its report comes by mail.
5. Leave the worktree, then `git worktree remove ../rr-release`. If git refuses because of files left in it, look at what they are before forcing anything.

Report what went live, the probe's result and anything skipped.

## Urgent fix

Branch from `origin/main`, pull request into `main` (`/commit` with base `main`), then steps 3 to 6 for that pull request. Afterwards open a pull request from `main` into `dev`, so `dev` has the fix.

## Rollback

`ssh railradius sudo railradius-deploy-swap rollback` restores what the last deploy of code replaced, nothing older. Data deployed alone, by the weekly refresh or by `deploy.sh data` or `store`, goes back with `rollback-data`, up to three deploys deep. Ask first unless the user asked for the rollback, then run step 6's checks.
