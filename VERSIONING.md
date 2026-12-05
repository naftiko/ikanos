# Versioning

Ikanos follows [Semantic Versioning](https://semver.org/): `MAJOR.MINOR.PATCH`, with a prerelease
suffix before a stable release.

## Where Ikanos is today

After the `0.4` and `0.5` previews, the project is in the **1.0 prerelease** phase:
`1.0.0-alpha1` to `1.0.0-alpha4`, then `1.0.0-beta1`, `1.0.0-beta2` and so on. Each prerelease is tagged `v<version>` (for example
`v1.0.0-beta10`) and published as a GitHub prerelease. The first stable release will be `1.0.0`
(1.0 GA). The [Roadmap](ROADMAP.md) lists what comes before it.

While Ikanos is in prereleases:

- any beta may contain breaking changes, see [BREAKING_CHANGES.md](BREAKING_CHANGES.md);
- only the latest release is supported, see [SECURITY.md](SECURITY.md#supported-versions).

## One version for everything

A release has one version, shared by:

- the CLI packages attached to the [GitHub release](https://github.com/naftiko/ikanos/releases);
- the Docker image, `ghcr.io/naftiko/ikanos` and `docker.io/naftiko/ikanos`;
- the Maven artifacts under the `io.ikanos` group on Maven Central (`ikanos-spec`, `ikanos-engine`,
  `ikanos-cli` and the other modules of the build);
- the **Ikanos Specification**: a capability declares the version it is written for in its
  `ikanos:` field, and the JSON Schema of each release pins that field to the release's version.

The [Releases](https://shipyard.naftiko.io/ikanos/latest/releases/) page lists every version with
its release date, end-of-life date, Java requirement and Maven group ID. The release notes of each
version are on [GitHub Releases](https://github.com/naftiko/ikanos/releases), and
[CHANGELOG.md](CHANGELOG.md) links to them.

## After 1.0 GA

Under Semantic Versioning, from `1.0.0` on:

- a **patch** release fixes bugs and does not change behaviour that works as documented;
- a **minor** release adds features and stays backward compatible;
- a **major** release may contain breaking changes.

**[DECISION NEEDED: the release cadence after 1.0 GA, and how long a minor line receives fixes.]**
