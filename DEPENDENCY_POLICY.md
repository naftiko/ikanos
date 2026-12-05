# Dependency Policy

How Ikanos keeps its dependencies, its build actions and its Docker image up to date and free of
known vulnerabilities.

## What is covered

- the Maven dependencies of every module (`pom.xml`), shaded into the CLI jar and shipped in the
  Docker image and the CLI packages;
- the GitHub Actions used by the workflows in `.github/workflows/`;
- the Docker image built from `deployment/Dockerfile`, including its base image and the Java runtime.

## How updates are found

- **Dependabot** checks the Maven dependencies and the GitHub Actions every week
  ([`.github/dependabot.yml`](.github/dependabot.yml)), with all the updates of one ecosystem grouped
  together. Version-update pull requests are turned off (`open-pull-requests-limit: 0`), so updates
  are not merged one by one as they appear.
- **Dependabot security updates** are enabled: when an advisory affects a dependency, Dependabot
  opens a pull request with the fixed version.
- **After every release**, a maintainer reviews the pending updates: safe ones are merged, the ones
  with breaking changes are planned as their own pull request, and the rest are closed with a reason.
- Larger upgrades, such as a new major version of Restlet, Jackson or the JDK, are made in their own
  pull request.

## Known vulnerabilities

The nightly quality gate ([`nightly-quality-gate.yml`](.github/workflows/nightly-quality-gate.yml))
runs on `main` from Monday to Friday. It builds a CycloneDX SBOM of the Maven dependencies and scans
it, the Docker image and the Dockerfile with Trivy. `HIGH` and `CRITICAL` findings turn it red.

<!-- The table and the acceptance rules below are the public copy of the Naftiko "Vulnerability
     Remediation Cadence" (golden-repo-naftiko, agents-shared/context/engineering.md, an internal
     repository). Change them there first, then here. -->

A finding is either fixed or explicitly accepted, within these times (calendar days, from the first
nightly that detects it):

| Severity | Triage | Fix within | Longest acceptance, fix available | Longest acceptance, no upstream fix |
|---|---|---|---|---|
| `CRITICAL` | same day | 7 days | 7 days | 30 days |
| `HIGH` | 1 business day | 14 days | 14 days | 30 days |
| `MEDIUM` | monthly review | 30 days | not gated | not gated |
| `LOW` | none | no deadline | not applicable | not applicable |

An accepted finding is listed in [`.trivyignore`](.trivyignore) with its reason and a revisit date
no later than the longest acceptance above. Renewing it takes a new, reviewed pull request.

A secret found by Gitleaks is handled as an incident: it is revoked and replaced at once.

To report a vulnerability in Ikanos itself, see [SECURITY.md](SECURITY.md).

## Choosing a new dependency

A pull request that adds a dependency should say why it is needed. The dependency needs a license
compatible with Apache-2.0. A dependency that only some users need is better placed in its own
module than in the engine.

## Java

Ikanos builds with JDK 25 (see [CONTRIBUTING.md](CONTRIBUTING.md#local-bootstrap)). The CLI packages
and the Docker image ship their own Java runtime, so users do not need to install one.
