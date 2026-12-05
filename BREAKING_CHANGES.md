# Breaking Changes

How Ikanos introduces, marks and announces a breaking change. For version numbers, see
[VERSIONING.md](VERSIONING.md).

## What counts as breaking

A change is breaking when a capability, a client or an embedding application that works with the
previous release stops working, or works differently, without being changed. For example:

- a keyword of the Ikanos Specification is removed, renamed, moved or made required, or a capability
  that validated before no longer validates;
- an exposed adapter (MCP, REST, Skills, Control) returns a different response shape or status for
  the same request;
- a CLI command or option is removed or changes meaning;
- a public Java API of an `io.ikanos` artifact changes incompatibly;
- a default value or configuration changes the runtime behaviour.

## Before 1.0 GA

During the 1.0 betas, **any beta may contain breaking changes**. The goal of the betas is to settle
the scope of 1.0 (see the [Roadmap](ROADMAP.md)), and that sometimes means changing a keyword or a
behaviour after it shipped.

Each capability also declares the specification version it targets in its `ikanos:` field, and the
schema of each release accepts only that release's version, so a capability is updated at every
upgrade.

## How a breaking change is marked

- **In the commit.** The commit follows [Conventional Commits](https://www.conventionalcommits.org/)
  with a `!` after the type (for example `fix!: ...` or `feat!: ...`) and a `BREAKING CHANGE:`
  footer that says what changed and what to do.
- **In the release notes.** In the [release notes](https://github.com/naftiko/ikanos/releases), each
  breaking change is flagged by an inline `> ⚠️ **Breaking change.**` callout under the feature it
  belongs to, with its migration steps. See [CHANGELOG.md](CHANGELOG.md).
- **In the documentation.** The specification and the guides on the
  [Shipyard](https://shipyard.naftiko.io/ikanos/latest/) describe the new form.

## After 1.0 GA

From `1.0.0` on, breaking changes go into major releases only, as Semantic Versioning requires.

**[DECISION NEEDED: the deprecation policy after 1.0 GA, for example how many minor releases, or how
long, a deprecated keyword or API keeps working with a warning before it is removed.]**
