# Dependency Policy

How Ikanos keeps its dependencies, its build actions and its Docker image up to date and free of
known vulnerabilities.

## What is covered

- the Maven dependencies of every module (`pom.xml`), shaded into the CLI jar and shipped in the
  Docker image and the CLI packages;
- the GitHub Actions used by the workflows in `.github/workflows/`;
- the Docker image built from `deployment/Dockerfile`, including its base image and the Java runtime.

## How updates are found

- **Dependabot security updates** are enabled: when a GitHub security advisory affects a Maven
  dependency or a GitHub Action, Dependabot opens a pull request with the fixed version.
- **Dependabot version updates are turned off.** [`.github/dependabot.yml`](.github/dependabot.yml)
  sets `open-pull-requests-limit: 0` for both ecosystems, so Dependabot opens no pull request for a
  new version that fixes no advisory.
- Other upgrades, such as a new version of Restlet, Jackson or the JDK, are made by hand, each in its
  own pull request.

## Known vulnerabilities

The nightly quality gate ([`nightly-quality-gate.yml`](.github/workflows/nightly-quality-gate.yml))
runs on `main` from Monday to Friday. It builds a CycloneDX SBOM of the Maven dependencies and scans
it, the Docker image and the Dockerfile with Trivy. `HIGH` and `CRITICAL` findings turn it red.

A finding is either fixed or explicitly accepted. An accepted finding is listed in
[`.trivyignore`](.trivyignore) with its reason and a revisit date.

**[DECISION NEEDED: public fix times by severity, the same ones as in
[SECURITY.md](SECURITY.md#what-happens-next).]**

A secret found by Gitleaks is handled as an incident: it is revoked and replaced at once.

To report a vulnerability in Ikanos itself, see [SECURITY.md](SECURITY.md).

## Choosing a new dependency

A pull request that adds a dependency should say why it is needed. The dependency needs a license
compatible with Apache-2.0. A dependency that only some users need is better placed in its own
module than in the engine.

## Java

Ikanos builds with JDK 25 (see [CONTRIBUTING.md](CONTRIBUTING.md#local-bootstrap)). The CLI packages
and the Docker image ship their own Java runtime, so users do not need to install one.
