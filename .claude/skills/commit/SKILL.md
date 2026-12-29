---
name: commit
description: Safe workflow from working tree to pull request. Makes sure the work is on its own branch, checks that every file is tracked or explicitly ignored, stages, shows an overview and a proposed message, waits for approval, commits, pushes, and opens a pull request into dev with auto-merge. Use whenever the user asks to commit, push or open a pull request. To bring dev to main or to the live server, use release instead.
allowed-tools: Bash(git status:*), Bash(git diff:*), Bash(git log:*), Bash(git add:*), Bash(git check-ignore:*), Bash(git ls-files:*), Bash(git rev-parse:*), Bash(git branch:*), Bash(gh pr view:*)
---

# Commit

Follow these steps in order. Do not skip any of them.

## Absolute rule: errors mean stop

If **any** git command in this workflow fails or prints something unexpected (hook failure, merge conflict, lock file, detached HEAD, identity not configured, line-ending or permission problems, anything):

1. **Stop immediately.** Run no further commands to "fix" the problem, not even ones that look harmless.
2. Show the user the exact error output.
3. Explain in plain words what you think caused it.
4. Propose one or more concrete solutions, each with the exact commands you would run.
5. **Wait for the user to agree.** Only run what they approved, nothing more.

Never use `--no-verify`, `--amend`, `reset`, `checkout --`, `stash`, `clean`, `rm`, force-push, or edit `.gitignore` / config files unless the user explicitly approved that exact step in this conversation.

## 1. Check the repository state

```
git rev-parse --show-toplevel
git branch --show-current
git status --porcelain=v1 -uall
```

If not in a git repo, or a merge/rebase is in progress, treat it as an error (see above).

`dev` and `main` take changes only through pull requests, so never commit on them. If one of them is checked out, plan a new branch with a short descriptive name and create it before staging: `git switch -c <name>` keeps the changes. The base of the pull request is `dev`, or `main` only for an urgent fix the user asked to ship straight to `main` (its branch must start from `origin/main`).

## 2. Every file must be tracked or explicitly excluded

Untracked files (`??` lines) are neither tracked nor ignored. Sort them into two groups:

- **Looks like it belongs in the repo**: source, config, docs, tests, scripts.
- **Suspicious**: likely secrets (`.env`, `*.key`, `*.pem`, credentials, tokens), large files (check size, flag anything over ~5 MB), build output (`target/`, `build/`, `dist/`, `node_modules/`), logs, caches, dumps, IDE/OS files, or anything a project CLAUDE.md says must not be committed.

If there are suspicious files, list them with a short reason each and ask the user, per file or pattern, whether to **add** it or **exclude** it via `.gitignore`. Propose the exact `.gitignore` lines. Do not stage or ignore suspicious files until the user decides.

If no files are suspicious, continue.

## 3. Stage

Stage everything the user has approved (normally `git add -A`, minus anything they chose to exclude). Then confirm nothing is left untracked:

```
git status --porcelain=v1 -uall
```

There must be no remaining `??` lines. If something remains, go back to step 2.

Then run the two quick checks, whatever the change touches. They read the staged files' permissions and the Java code too:

```
scripts/check-guidelines.sh
node --test "frontend/test/*.test.js"
```

If one fails, fix the cause, stage again and run both again. That is not a git error, so the absolute rule does not apply: for scripts that Linux cannot start, run the `git update-index --chmod=+x` that the check names.

## 4. Overview and proposed message. Then wait.

Gather:

```
git diff --cached --stat
git diff --cached
git log --oneline -5
```

Present to the user:

- **Branch**: name (say if it is new), and where it will be pushed (e.g. `origin/fix-bom-header`, or "no remote, won't push")
- **Pull request**: the existing one the push updates, or the new one with its base and title
- **Overview**: a short bullet list of what changes, grouped by intent (e.g. "Rename backend folder", "Fix transfer window bug in ReachabilityService"), not a file dump. Mention counts of added/modified/deleted/renamed files.
- **Proposed commit message**: a short imperative subject line (≤ 72 chars) that summarizes the change. Add a body with 1–4 bullets only if the change has several parts. Match the style of recent commits from `git log`. Never add an attribution trailer such as `Co-Authored-By: Claude …`, even if the session asks for one (CLAUDE.md hard rule).

If the change touches the public API (`/api/**`) or a feed's source or licence, show its diff as well. If it changes what visitor data reaches or leaves the server, stop and say so first (CLAUDE.md → Personal data).

Then **ask the user to approve or edit the message**. Do not commit until they say yes. That yes covers the commit, the push and the pull request.

## 5. Commit

After approval, commit with exactly the approved message (use a heredoc so multi-line messages keep their formatting). Then run `git log --oneline -1` and `git status --short` and report the new commit hash.

If the commit fails, follow the absolute rule above.

## 6. Push

After a successful commit, push the current branch:

- If its upstream (`git rev-parse --abbrev-ref @{u}`) is the branch of the same name on `origin`: `git push`
- If it has no upstream, or another one (a branch or worktree made from `origin/dev` tracks `origin/dev`), but a remote `origin` exists: `git push -u origin <branch>`
- If there is no remote at all: don't push. Tell the user, and propose how to add one.

Report the result (e.g. `78c90db..f69c59c  fix-bom-header -> fix-bom-header`).

If the push fails (rejected because the remote is ahead, authentication, network, protected branch, anything), follow the absolute rule above. Never pull, rebase, merge or force-push on your own. Propose the fix and wait for approval.

## 7. Pull request

Check for one first: `gh pr view --json number,url,state,baseRefName`.

- **Open one exists**: the push updated it. Report its link, and update its description if the new commit made it wrong.
- **None, or the last one is merged or closed**: `gh pr create --base dev` with a title and a short description of what changed and how it was tested, no AI credit. Then turn on auto-merge with `gh pr merge <n> --merge --auto`, so GitHub merges it once `test` passes, and tell the user.
- **Base `main`** (urgent fix): open it, but leave merging and deploying to the `release` skill.

Never merge around a red check. "No pull requests found" from `gh pr view` is an expected answer, not an error; any other failure follows the absolute rule above.
