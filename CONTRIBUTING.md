# Contributing to Ikanos

> We welcome **all** contributions to Ikanos, from the smallest to the largest — they all make a positive impact. This guide applies to both human developers and AI-assisted coding agents.

---

## TL;DR

1. Open an **Issue** before starting work
2. Fork the repo and branch from `main` (`feat/`, `fix/`, `chore/`)
3. Keep PRs **atomic**, rebased on `main`, with CI green
4. A **maintainer** will review and merge your PR
5. All contributions are accepted under the [Apache 2.0 License](https://github.com/naftiko/ikanos-mcp-framework/blob/main/LICENSE.md)

---

## Local Bootstrap

Before contributing, ensure your local environment has at least JDK 25 and Maven.

**Required:** JDK 25, Maven 3.9+

```bash
java -version    # must be 25+
mvn -version     # must be 3.9+
```

Trivy and Gitleaks are **not required locally** — they run automatically in CI. The `pr-check` scripts use them if installed, but `mvn clean test` is enough to validate your changes before a PR.

If you still want to run the full pre-PR checks locally, install [Trivy](https://github.com/aquasecurity/trivy#installation) and [Gitleaks](https://github.com/zricethezav/gitleaks#installation), then run:

```bash
# Unix/macOS
bash ./scripts/pr-check-mac-linux.sh

# Windows (PowerShell)
.\scripts\pr-check-wind.ps1
```

---

## Bugs & Features

- Report bugs and suggest features in the [Issue Tracker](https://github.com/naftiko/ikanos-mcp-framework/issues)
- Please **search existing issues** before creating a new one to avoid duplicates
- When opening an issue, select the appropriate **template** — GitHub will guide you through the required fields:
  - **Bug Report** — for unexpected behavior or broken functionality
  - **Feature Request** — for new capabilities or improvements
- Discuss the issue directly in the thread before starting implementation
- To report a security vulnerability, do **not** open an issue: follow [SECURITY.md](SECURITY.md)

### Issue triage

Every new issue starts with the `needs confirmation` label: the issue forms add it, and the
[triage workflow](.github/workflows/triage-new-issues.yml) adds it to an issue opened without any
label. A maintainer then triages it, replacing `needs confirmation` with a status, keeping or correcting
the type, and adding a priority to the issues the team plans to work on. The labels:

| Kind | Labels | Meaning |
|---|---|---|
| Type | `bug`, `enhancement`, `question` | What the issue is |
| Status | `needs confirmation` | Not triaged yet |
| | `needs repro` | Plausible, but needs steps or a capability that reproduce it |
| | `ready for work` | Triaged and specified enough for anyone to pick up |
| | `good first issue`, `help wanted` | Open to outside contributors |
| Priority | `P0` | Highest priority, such as a security issue or a broken release: fixed first |
| | `P1`, `P2`, `P3` | High, medium and low priority |

The `needs confirmation` label is added automatically, so it only says the issue was received.

### Project policies

- [SECURITY.md](SECURITY.md): how to report a vulnerability
- [ROADMAP.md](ROADMAP.md) and [CHANGELOG.md](CHANGELOG.md): what is coming, and what shipped

---

## Code Contributions

### 1. Fork & branch

- Fork the repository and create a branch from `main`
- Follow branch naming conventions:

| Prefix | Purpose |
|--------|-------------------------------|
| `feat/` | New feature or capability |
| `fix/` | Bug fix |
| `chore/` | Maintenance, deps, refactoring |

### 2. Develop

- Before changing engine code, read the matching sections of the [architecture doc](modules/ikanos-docs/architecture.md), which explains the modules, the startup sequence and the path of a request. After your change, check that those sections are still accurate, and update them in the same PR if they are not. The changes that require an update are listed in [AGENTS.md](AGENTS.md#contribution-workflow).
- Follow [Conventional Commits](https://www.conventionalcommits.org/) for commit messages:

        feat: add OAuth login
        fix: handle null customer ID
        chore: bump dependencies

- Mark a **breaking change** with a `!` after the type and a `BREAKING CHANGE:` footer that says what
  changed and what to do:

        feat!: rename the `foo` keyword to `bar`

        BREAKING CHANGE: capabilities that use `foo` must use `bar`.

- **Rebase on `main`** before requesting a review — we maintain a linear history (no merge commits)
- **Sign off every commit** — by contributing, you certify the
  [Developer Certificate of Origin](https://developercertificate.org/): you wrote the change, or
  you have the right to submit it under the project's licence. `git commit -s` adds the required
  `Signed-off-by:` trailer, which must match your commit author identity:

        git commit -s -m "feat: add OAuth login"

  The [DCO check](https://probot.github.io/apps/dco/) is **required** — one unsigned commit blocks
  the whole PR, so make `-s` a habit rather than something to retrofit. If you forgot it, add it
  to the last commit with `git commit -s --amend --no-edit`, or to every commit on the branch with
  `git rebase --signoff origin/main`; both rewrite history, so finish with
  `git push --force-with-lease`.
- Use `git push --force-with-lease` (never `--force`)
- Run the local validation script before opening your PR:

        # Unix/macOS
        bash ./scripts/pr-check-mac-linux.sh

        # Windows (PowerShell)
        .\scripts\pr-check-wind.ps1

### 3. Open a Pull Request

Submit your work via a [Pull Request](https://github.com/naftiko/ikanos-mcp-framework/pulls):

- [ ] Fill in the **PR template** (`.github/PULL_REQUEST_TEMPLATE.md`, loaded automatically by GitHub)
- [ ] Link the related Issue
- [ ] Ensure **CI is green** (build, tests, schema validation, security scans)
- [ ] Keep it **small and focused** — one concern per PR

### 4. Review & merge

- A maintainer will be assigned automatically, or you can mention `@naftiko/core`
- Expect feedback within a few business days
- Address requested changes by pushing new commits
- Once approved, a **maintainer will handle the merge** — you don't need to do anything else

> 💡 **First-time contributors**: don't hesitate to open a draft PR early if you want guidance before your work is complete.

---

## For AI Agents

This section provides **machine-readable guidance** for AI coding agents contributing to this repository.

### Repository context

- **Language**: Java 25, Maven (multi-module: `ikanos-spec`, `ikanos-engine`, `ikanos-cli`, `ikanos-docs`)
- **Specification**: The Ikanos Specification defines the capability schema. See `modules/ikanos-spec/src/main/resources/schemas/ikanos-schema.json` for the latest JSON Schema.
- **Examples**: `modules/ikanos-spec/src/main/resources/schemas/examples/` contains capability examples. `modules/ikanos-docs/tutorial/` contains step-by-step tutorial capabilities.
- **Test fixtures**: `modules/ikanos-engine/src/test/resources/` and `modules/ikanos-cli/src/test/resources/` contain YAML capabilities used for unit tests.
- **Shipyard**: the [Naftiko Shipyard](https://shipyard.naftiko.io/docs/1.0.0-alpha3/ikanos/) contains the full specification, tutorials, FAQ, and use cases.

### Agent contribution rules

- Follow **all human contribution rules** above — no exceptions
- Branch, commit, and PR naming conventions are mandatory
- PRs must pass all CI checks (build, tests, Trivy, Gitleaks, schema validation)
- Keep changes **atomic**: one logical change per PR
- Always include a clear PR description explaining the problem and solution
- Do **not** modify CI/CD workflows, security configs, or branch protection rules to bypass, weaken, or route around an existing safeguard; editing them as a legitimate, necessary part of the current task is allowed — judge by intent, not topic (see `agents-shared/context/agent-universal.md` in golden-repo-naftiko, "CI/CD and safeguard files — intent, not topic")
- Keep the Ikanos Specification as a **first-class citizen** in your context

### Writing tests — handling the spec version

The Ikanos schema pins the spec version via `"const"` (e.g. `1.0.0-alphaN`). Any test
material that mentions `ikanos: "<version>"` must stay in sync with the project version
declared in `pom.xml`. To avoid the silent drift we have hit in the past, follow these
two rules:

- **Inline YAML inside Java sources** (text blocks, string literals, etc.) **must not**
  hardcode the spec version. Use `io.ikanos.spec.util.VersionHelper.getSchemaVersion()`
  and inject the value with `String.formatted(...)`:

  ```java
  import io.ikanos.spec.util.VersionHelper;

  private static final String IKANOS = VersionHelper.getSchemaVersion();

  String yaml = """
      ikanos: "%s"
      kind: Capability
      // ...
      """.formatted(IKANOS);
  ```

  Rationale: `VersionHelper` reads the Maven-filtered `version.properties`, so the
  version follows `pom.xml` automatically — no manual update needed on a version bump.
  Do **not** add placeholders to the published schema JSON itself; it must remain a
  ready-to-consume artifact.

- **YAML / JSON test fixtures** (files under `src/test/resources/`, examples, tutorial
  capabilities, the `yaml` example in `README.md`, etc.) keep a real version string. Whenever you add a new fixture path
  or file extension that contains `ikanos: <version>`, **update
  `scripts/sync-schema-version.py`** so the next version bump picks it up. At minimum
  check:
  - the directories scanned by `find_files(...)` cover your new location;
  - the file suffix is included (currently `.yml`, `.yaml`, `.json`, and `.md` for the
    `yaml` code blocks of `README.md`);
  - if the matching pattern in `scripts/ikanos_version.py` needs to be extended, do
    it in the same PR.

  Run the script locally after editing to confirm it touches your new file:

  ```bash
  python scripts/sync-schema-version.py
  ```

### Key files for agent context

| File / Path                                                                      | Purpose |
|----------------------------------------------------------------------------------|---|
| `modules/ikanos-spec/src/main/resources/schemas/ikanos-schema.json`              | Ikanos Specification JSON Schema (latest) |
| `modules/ikanos-spec/src/main/resources/schemas/examples/`                       | Capability examples: `cir.yml`, `notion.yml`, `skill-adapter.yml`, `multi-consumes-*.yml`... |
| `modules/ikanos-spec/src/main/resources/rules/ikanos-rules.yml`                  | Polychro ruleset (cross-object consistency, quality, security) |
| `modules/ikanos-docs/architecture.md`                                            | How the engine works: modules, startup, request path, invariants |
| `modules/ikanos-docs/tutorial/`                                                  | Step-by-step tutorial capabilities (`step-1-` to `step-10-`) |
| `modules/ikanos-engine/src/test/resources/` and `modules/ikanos-cli/src/test/resources/` | Test fixtures (not examples) |
| `.github/workflows/`                                                             | CI/CD pipelines |
| `scripts/pr-check-wind.ps1`                                                      | Local pre-PR validation (Windows) |
| `scripts/pr-check-mac-linux.sh`                                                  | Local pre-PR validation (Unix/macOS) |
| `CONTRIBUTING.md`                                                                | This file |

---

## License

All contributions are accepted under the [Apache 2.0 License](https://github.com/naftiko/ikanos-mcp-framework/blob/main/LICENSE.md).

> ⚠️ You must ensure you have **full rights** on the code you are submitting, for example from your employer.