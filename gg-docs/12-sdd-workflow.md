# 12 — SDD workflow

How a feature goes from the roadmap to merged code with **Spec Kit** (GitHub), and what to do when
something changes halfway. SDD means spec-driven development: agree in writing on what to build, then
build it and check the result against what was written. Why we use it: ADR-029.

## What needs a spec

| Change | Path |
|---|---|
| A feature from the [roadmap](./05-roadmap.md) | The full flow below |
| Anything that changes how the services work together: an event, a saga step, a new status | The full flow |
| A bug where the right behaviour is clear | `fix/…` branch: a failing test, the fix, a review, a pull request |
| Library upgrades, docs, configuration | `chore/…` or `docs/…` branch and a pull request |

If a bug fix turns out to change how the services work together, stop and write a spec.

## What each file is for

| File | Answers | Changes when |
|---|---|---|
| `gg-docs/` | What the project is. **The source of truth** | A decision changes |
| `.specify/memory/constitution.md` | The rules every feature must pass, taken from `gg-docs/` | A project-wide rule changes |
| `specs/NNN-feature/spec.md` | **What** this feature does and how we know it works | Its behaviour changes |
| `specs/NNN-feature/plan.md` | **How** we build it: services, events, tables, approach | The technical approach changes |
| `specs/NNN-feature/tasks.md` | The **steps**, in order, with checkboxes | Work is found, split or finished |
| Code and tests | The result | Always last |

Each level follows from the one above it. If two disagree, the higher one wins.

## The normal flow

```mermaid
flowchart TD
  D["Next feature in the roadmap"] --> S["/speckit-specify + /speckit-clarify"]
  S --> A1{{"Diego approves the spec"}}
  A1 --> P["/speckit-plan, and an ADR if a decision is made"]
  P --> A2{{"Diego approves the plan"}}
  A2 --> T["/speckit-tasks + /speckit-analyze"]
  T --> I["/speckit-implement, one user story at a time"]
  I --> R["Reviewers for the languages that changed"]
  R -->|next story| I
  R -->|all stories done| C["/speckit-converge"]
  C -->|gaps found| I
  C -->|converged| F["Database and security review, then a live check"]
  F -->|problems found| I
  F --> A3{{"Diego tries it and approves"}}
  A3 --> M["Pull request, CI, Diego merges"]
```

One feature at a time, each on its own branch. Spec Kit creates the folder `specs/NNN-feature-name/`
but not the branch, so start with `git switch -c NNN-feature-name main`, using the next free number:

| Step | Who | Diego |
|---|---|---|
| `/speckit-specify` with the roadmap row, the related ADRs and code health items | Main session | – |
| `/speckit-clarify`; answers go back into the spec, and into an ADR if they decide something | Main session | Answers questions, **approves the spec** |
| `/speckit-plan`, with [03](./03-architecture.md) and [09](./09-data-model.md) as context | Main session | **Approves the plan** |
| `/speckit-tasks`, then `/speckit-analyze` to check that spec, plan and tasks agree | Main session | – |
| `/speckit-implement`, tests first | Main session | – |
| Review after each user story | The reviewers below that match the changed files, in parallel | – |
| `/speckit-converge`, repeated with implement until it reports "Converged" | Main session | – |
| Final review | `database-reviewer` if SQL changed, and `security-reviewer`, in parallel | – |
| Live check in a throwaway stack (`live-check` skill) | Main session | **Tries it and approves** |

**Reviewers**

| Changed files | Agent |
|---|---|
| `gg-catalog`, `gg-inventory` | `ecc:go-reviewer` |
| `gg-orders` | `ecc:java-reviewer` |
| `.ts` in `gg-storefront` | `ecc:typescript-reviewer` |
| `.tsx` in `gg-storefront` | `ecc:react-reviewer` |
| Migrations, SQL, JPA queries | `ecc:database-reviewer` |
| Every feature, once, at the end | `ecc:security-reviewer` |

They only report; the main session makes the fixes. Give each one the spec, `CLAUDE.md` and the rule
"pnpm only", because some of their prompts say `npm` or `npx`.

**What runs in parallel**

- **Reviewers:** yes.
- **Builders:** at most two, and only for `[P]` tasks in different services.
- **Tests:** Go, Java and the frontend can run at the same time. Never two runs of the same service.
- **Features:** one at a time.

## Effort level

How hard Claude thinks at each step. Diego changes the level with `/effort`.

| Step | Effort |
|---|---|
| `/speckit-specify`, `/speckit-clarify`, `/speckit-plan`, `/speckit-analyze` | `xhigh` |
| `/speckit-tasks`, `/speckit-implement`, `/speckit-converge` | `high` |
| Small mechanical work (config, doc fixes) | `medium` |
| Hard tasks: anything that changes the order of events, locking, or what happens to money | `xhigh`, for that task only |

- Go back to `xhigh` if the same task fails twice, or if the fix needs a plan change.
- Claude reminds Diego at the start of a step when the level should change, and names any hard tasks
  when `tasks.md` is finished.

## When something changes halfway

This is normal: some things only show up while building. The rule is: **find the highest file that is
now wrong, fix it there first, then work down to the code.** Never leave the code doing something the
spec doesn't say.

### Which file to start from

| What came up | Example | Start at | Diego |
|---|---|---|---|
| **The code is wrong**, the spec is right | A repeated event releases stock twice | Code: a failing test, then the fix | – |
| **A step is missing or wrong** | No task for the dead-letter topic of a new event | `tasks.md` | – |
| **The approach doesn't work** | Stripe can't cancel a payment in that state | `plan.md`, plus `03` or `09` if they say the same | **Approves** |
| **The behaviour should change** | Unpaid orders should expire after 10 minutes, not 15 | `spec.md`, plus `02` if it says the same | **Approves** |
| **A project-wide rule or decision is wrong** | An ADR can't hold | A new ADR and the affected doc, then the constitution, then the spec | **Approves** |
| **A new idea**, not needed now | "Customers could cancel their own orders" | The [roadmap](./05-roadmap.md), under Phase 5, and carry on | Decides later |

### Steps

1. **Pause** the affected task. Tasks that don't depend on it can continue.
2. **Save the state:** commit the work that passes its tests, so the change is easy to review and undo.
3. **Explain it to Diego** when the table asks for approval: what was found, which decision it touches,
   the options with their cost, and a recommendation.
4. **Edit from the top down**, starting at the file from the table. Edit the existing files; don't run
   `/speckit-specify` again, because it starts a new feature.
   - **Plan:** edit the affected part. If most of it is wrong, redo it with `/speckit-plan` and approve
     it again.
   - **Tasks:** edit by hand. `/speckit-tasks` writes the list again, which can lose the finished
     checkmarks. If finished work has to change, add a new task for it.
5. **Check** with `/speckit-analyze`. It reports disagreements between spec, plan and tasks, and changes
   nothing.
6. **Continue** with `/speckit-implement`, then `/speckit-converge`.

### Special cases

- **The problem is in code that is already merged:** fix it on its own branch from `main`, merge that,
  then bring `main` into the feature branch.
- **The change is bigger than the feature:** finish or cut the current feature to something that works,
  then add the rest to the roadmap.
- **The feature turns out to be a bad idea:** stop, record why in an ADR, and close the branch without
  merging.

## After the merge

`specs/NNN-feature/` stays in the repository as a record of how the feature was built, and is not
updated any more. Only `gg-docs/` is kept current: update the roadmap status, `03` and `09` in the
feature's own pull request.

## Commands

- The skills (`/speckit-…`) run in Claude's chat, one at a time.
- The command-line tool is pinned for this repository: `uvx --from specify-cli==1.5.1 specify …`.
- `/speckit-analyze` only reports. `/speckit-converge` only adds tasks. Neither one edits the spec, the
  plan or the code.
