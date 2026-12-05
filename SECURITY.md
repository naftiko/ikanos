# Security Policy

## Reporting a vulnerability

Please **do not** report security vulnerabilities in public issues, pull requests or discussions.

Report them privately through GitHub instead:

1. Open the [Security tab](https://github.com/naftiko/ikanos/security) of this repository.
2. Click **Report a vulnerability**. This opens a private
   [security advisory](https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing-information-about-vulnerabilities/privately-reporting-a-security-vulnerability)
   that only you and the maintainers can see.

Please include, where you can:

- the Ikanos version (`ikanos --version`, the Docker image tag or the Maven artifact version) and the runtime (CLI package, Docker or embedded engine);
- a minimal capability file and the steps that reproduce the issue;
- the impact you expect: what an attacker gains and under which conditions.

**[DECISION NEEDED: an alternative private contact, such as a `security@` address, for reporters who cannot use GitHub.]**

## What happens next

The maintainers acknowledge the report, confirm or decline it, agree on a fix and a disclosure date
with you, and publish a GitHub security advisory with the fixed release.

**[DECISION NEEDED: public fix times by severity, and the time to acknowledge a report. They also
apply to `P0` issues (see [CONTRIBUTING.md](CONTRIBUTING.md#issue-triage)) and to known
vulnerabilities in the dependencies (see [DEPENDENCY_POLICY.md](DEPENDENCY_POLICY.md)). SEP-1730
Tier 1 asks for security and critical bugs to be resolved within 7 days.]**

## Supported versions

Ikanos is in 1.0 betas. Each release is listed on the
[Releases](https://shipyard.naftiko.io/ikanos/latest/releases/) page with its end-of-life date: a
beta reaches its end of life when the next one is released, so security fixes go into the
**latest release only**. Upgrade to it to receive them.

| Version | Supported |
|---|---|
| Latest 1.0 beta | Yes |
| Earlier 1.0 betas and alphas | No |

**[DECISION NEEDED: the support window for 1.0 GA and later releases, for example the latest minor
only, or the latest two minors.]**

## Dependencies and the image

Known vulnerabilities in the dependencies and in the Docker image are found by scheduled scans and
fixed on a set cadence. See [DEPENDENCY_POLICY.md](DEPENDENCY_POLICY.md).

## What the engine guarantees

For what a capability contains by construction, and what it does not, see the
[Security Posture](https://shipyard.naftiko.io/ikanos/latest/security-posture/) page.
