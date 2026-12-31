---
notion_page_id: 3894adce-3d02-8125-9097-df2f13767bbc
notion_last_sync: 2026-06-26T13:25:14Z
---

# Feature Coverage Tracker — Ikanos Engine

**Issue**: [#578](https://github.com/naftiko/ikanos/issues/578) / sub-issue [#590](https://github.com/naftiko/ikanos/issues/590)
**Last updated**: 2026-11-27
**Scope**: Disk + Notion ITD cross-checked (see limitations for the residual caveat).
**Model**: 1 design doc = 1 feature.

> **Notion mirror — sync contract.** This document is mirrored to a page in the
> Internal Tech Documentation (ITD) Notion database
> (`2e14adce-3d02-8063-8426-eec9aedf3a5e`). The mirror reuses the **sync-pointer formalism** of
> the `design-itd-sync` skillset (the two `notion_page_id` / `notion_last_sync` frontmatter
> fields above) — but **this is not a design doc**: it is a factual tracker, so none of the
> design doc-specific machinery applies (no `Status`-maturity mapping, no header-block→property
> contract).
>
> **Expected flow today: VS Code → Notion.** The **source of truth is this file**, edited from VS
> Code alongside the code it measures; the Notion page is the downstream mirror. The convention is:
> after every edit of this file, re-push the ITD page — don't edit the Notion page and expect it to
> flow back. On each successful push, bump `notion_last_sync` (frontmatter, UTC `Z`) to the
> push-completion time; `notion_page_id` is written once on first push and never overwritten. The
> mirror page is [`3894adce…`](https://app.notion.com/p/3894adce3d0281259097df2f13767bbc) in the
> ITD database.
>
> This is a **default direction, not a guaranteed invariant**: full bidirectional reconciliation
> (conflict detection via `notion_last_sync` vs Notion's `last_edited_time`) is **deliberately not
> set up** — it would be speculative for a need that has not materialised. The frontmatter socle is
> intentionally **direction-neutral**, so if a two-way need ever arises (the `design-itd-sync`
> skillset, now served from `golden-repo-naftiko`, could adopt this doc), the reconciliation can be
> layered on **without changing these two fields** — nothing here presumes one-way only.

> **This is a living tracking document, not a one-shot audit.** It started as the #578 e2e
> coverage audit, but it is meant to be **kept up to date** as features ship and tests are added.
> It tracks, per feature/design doc, two things over time:
>
> 1. **Test coverage** — does a shipped feature have an end-user integration test, and at which
>    level (PACKAGE / JVM / NONE)?
> 2. **Implementation phases** — which phases declared in the design doc's *Roadmap* are
>    **actually delivered** today (reconciled against the engine + the GitHub issues), and which
>    remain.
>
> **Maintenance rule**: whenever a PR ships a design doc phase or adds an end-user test, update the
> matching row in the [feature table](#feature-table) — the `Phases` count and the `Coverage`
> status — and bump **Last updated** above.

> **Test scope**: coverage by **end-user integration tests** only — the capability is *launched*
> and driven from the outside. Whether a feature is unit-tested is **out of scope** here (owned by
> the `ikanos-100-percent-coverage` / JaCoCo quality gate). Unit tests are not counted in this
> tracker.

---

## Coverage model — two non-orthogonal levels

Testing a feature by booting the adapter **in-process on the JVM** (what the tutorials do)
validates the **engine feature**, but it bypasses the **CLI and the packaging** (the jlink package /
Docker / `ikanos serve`). A bug in the CLI, or a JDK module or class missing from the package, would
go unnoticed. The two concerns are chained, not orthogonal: a feature is only *fully* validated
end-to-end when it is exercised through the **path the user actually runs** — the installed package.

| Status | Meaning | Implies |
|---|---|---|
| **PACKAGE** | Level 2 — the capability is launched from the **installed CLI package** (`ikanos serve` from the jlink package that `install.sh` / `install.ps1` install, or the Docker image built from `deployment/Dockerfile`) and driven from the outside. | Level 1 (the feature is necessarily exercised too). |
| **JVM** *(partial)* | Level 1 only — the adapter is booted **in-process on the JVM** (`io.ikanos.tutorial.*` via `startServerFromSpec()`), against a real backend (Microcks). The feature is validated; the packaged path is **not**. Easy to upgrade to PACKAGE. | — |
| **NONE** | No end-user integration test. In-process tests that merely load a spec without booting an HTTP server, and unit tests, count as NONE here. | — |

**Where the coverage comes from today** — three layers run every night
(`.github/workflows/nightly-quality-gate.yml`, cron 3h):

- **`test-and-analyze`** — starts Microcks (Docker), imports the OpenAPI specs, runs `mvn clean
  verify` (the tutorial suite). The **consumed backend** is real and dockerized, but the **Ikanos
  capability is booted on the JVM**. → **Level 1 (JVM)** for the tutorial-covered features. ✅
- **`integration-tests`** → `validate-tuto-examples.yml` — the tutorial examples. Also JVM. ✅
- **`smoke-tests`** → `publish-cli-packages.yml` — **builds the jlink package (jar + trimmed JRE) on
  4 OS**, installs it with the real `install.sh` / `install.ps1`, then the `test-package` job runs the
  **installed CLI itself**: `create`, `validate`, `serve` with a real HTTP `GET` on a REST mock
  (`serve-rest-mock.ikanos.yaml`), an outbound HTTPS call (`serve-https-outbound.ikanos.yaml`), and, on
  Linux and macOS, real requests to every control port route (`serve-http.ikanos.yaml`,
  [#608](https://github.com/naftiko/ikanos/issues/608)). The fixtures are in
  `ikanos-cli/src/test/resources/package-regression/`. → **Level 2 (PACKAGE)**. ✅

So PACKAGE coverage **exists and runs nightly** — but it is **narrow**: a few generic fixtures. It
proves the package boots, serves REST and the control port over real HTTP, and has the JDK modules
it needs; it does **not** validate features one by one at the package level.

> **Central structural finding**: PACKAGE coverage is **not per-feature**. Only the **REST** and
> **Control** adapters and the **CLI** (`create`/`validate`/`serve`) are exercised through the
> installed package; the **MCP** adapter and the advanced features (lookup, aggregates, auth,
> imports, OTel, tunnel) have **no package-level validation**. The nightly e2e features and the
> `scripting-image` check (script steps) run some of them in the Docker image instead. Most
> features sit at JVM. Lifting a JVM-partial feature to PACKAGE is cheap (the harness and fixtures
> already exist); covering a NONE feature from scratch is the larger effort.

> **History.** Until [#914](https://github.com/naftiko/ikanos/issues/914) (engine 1.0.0-beta9) the
> CLI was also released as a GraalVM native binary, and this level was called NATIVE: the nightly
> `smoke-tests` built that binary and ran the same checks on it, with regression guards for its
> hand-maintained `reflect-config.json` ([#581](https://github.com/naftiko/ikanos/issues/581),
> [#594](https://github.com/naftiko/ikanos/issues/594), [#855](https://github.com/naftiko/ikanos/issues/855)).
> The jlink package replaced it; the control port guard moved to the package workflow.

---

## What this document does NOT do

It does not propose test designs and does not implement tests. It tracks facts (coverage + phase
delivery). The follow-up sub-issues (family A / B) are the actionable test output.

---

## Feature table

- **Delivery**: `SHIPPED` / `PARTIAL` / `NOT_IMPL` / `REMOVED` (taken out of the engine; the row is kept for history) — sourced from `gap-analysis-report.md` + engine presence, **not** the design doc `Status` field (unreliable).
- **Coverage**: `PACKAGE` / `JVM` / `NONE` per the model above.
- **Phases**: delivered / total phases declared in the design doc's roadmap — a coarse count (e.g. `2 / 6`). When no count applies, one of three explicit labels: `no phasing` (a design doc exists but declares no phased roadmap — delivered in one block), `no dedicated design doc` (a base-spec engine primitive covered only by the generic capability spec, with no design doc of its own), or `unverified` (a phased design doc exists but the delivered-count is not yet reconciled). Design docs were cross-checked against **both** the local disk (`internal-docs/design-docs/` + `internal-docs/archives/`) **and** the Notion ITD database.

| # | Design doc (feature) | Delivery | Coverage | Phases | Evidence — test(s) / launch path |
|---|---|---|---|---|---|
| 1 | MCP HTTP exposition (`type: mcp`, tools) | SHIPPED | JVM | no dedicated design doc | Steps 1–8, 11, 12 boot the MCP adapter in-process; nightly runs them against Microcks. No launch from the package. Base-spec primitive (Generic Capability Spec), no phasable design doc of its own. |
| 2 | Mock mode (`MockOutputParameter`) | SHIPPED | JVM | no dedicated design doc | `Step1ShipyardMcpClientIntegrationTest` (in-process boot). The ITD *Capability Mocking & Resolution Policies* design doc describes a broader future `scenarios`/`resolution` model, not this shipped base-spec primitive. |
| 3 | Consumed HTTP + output shaping | SHIPPED | JVM | no dedicated design doc | Steps 2–7 (in-process boot, Microcks backend). Base-spec primitive. |
| 4 | Consumed auth — bearer | SHIPPED | JVM | no dedicated design doc | `Step3ShipyardMcpClientIntegrationTest`. Base-spec auth scheme. |
| 5 | Consumed auth — basic / apikey / digest | SHIPPED | PACKAGE | no dedicated design doc | Basic and apikey (header, query, raw `Authorization`) are covered by the nightly `consumed-auth` feature (`.github/e2e/resources/features/consumed-auth/`): the engine image runs against Microcks behind an authenticating proxy (`authgw`), each scheme as a correct / wrong-credentials pair. **Digest is not covered**: the engine does not answer the 401 digest challenge yet, so those tests wait for that fix ([#1129](https://github.com/naftiko/ikanos/issues/1129)). Base-spec auth schemes. |
| 6 | Request body — JSON | SHIPPED | JVM | no dedicated design doc | `Step6ShipyardMcpClientIntegrationTest` (write operations). Base-spec primitive. |
| 7 | Request body — form-urlencoded / multipart / text / raw | SHIPPED | JVM (multipart, binary) / NONE (form, text, raw) | no dedicated design doc | **Multipart and binary**: `FileInputsIntegrationTest` boots an MCP and a REST adapter on real ports in-process and sends a file to a stub upstream, as a `multipartForm` part (from an MCP `tools/call` with an inline file, and from a REST `multipart/form-data` upload) and as a `binary` body, asserting the exact bytes, boundary and part headers the upstream receives ([#1044](https://github.com/naftiko/ikanos/issues/1044)). `McpMultipartFormBodyIntegrationTest` covers a multipart body from MCP in-process. **form-urlencoded / text / raw**: no end-user test sends these content types yet. Base-spec primitives. |
| 8 | Multi-step orchestration (call + lookup) | SHIPPED | JVM | no dedicated design doc | `Step7ShipyardMcpClientIntegrationTest`. Base-spec orchestration steps. |
| 9 | Aggregates + `ref` (REST + MCP reuse) | SHIPPED | NONE | no dedicated design doc | `AggregateIntegrationTest` / `AggregateSharedMockIntegrationTest` load the spec in-process **without booting an HTTP server** → NONE. `step-9-shipyard-aggregates.yml` fixture exists but **has no test class**. |
| 10 | REST exposition (`type: rest`) | SHIPPED | PACKAGE | no dedicated design doc | JVM via `Step10ShipyardRestAdapterIntegrationTest`; **also PACKAGE** — the nightly `smoke-tests` serves `serve-rest-mock.ikanos.yaml` from the installed jlink package on 4 OS and sends a real `GET /greet` (200 with the expected body). Until #914 the same check ran on the native binary, where it found the HTTP hang fixed in [#594](https://github.com/naftiko/ikanos/issues/594). |
| 11 | Skill server adapter (`type: skill`) — **removed** | REMOVED | — | 4 / 4 | Removed in step 3 of [#898](https://github.com/naftiko/ikanos/issues/898): the `io.ikanos.engine.exposes.skill` and `io.ikanos.spec.exposes.skill` packages, the `ExposesSkill` / `ExposedSkill` / `SkillTool` schema definitions and `SkillIntegrationTest` are gone. A capability that still declares `type: skill` fails at load (`ServerSpecDeserializer`), in `ikanos validate` and in Polychro lint (`ikanos-skill-adapter-removed`, severity `error`) with the same message pointing to the `skills` block of `type: mcp`. Successor: #41. The package fixture's skill port is now a skills-only MCP adapter. Design doc `archives/agent-skills-support.md` (ITD: *Agent Skills Support*) — all 4 roadmap phases shipped as base-spec `type: skill` before the removal. |
| 12 | Bindings (`binds:`, file/vault) | SHIPPED | JVM | no dedicated design doc | Steps 3–11 load `shared/secrets.yaml`. Base-spec primitive. |
| 13 | Fleet manifest (`catalog-info.yaml`) | SHIPPED | JVM | no dedicated design doc | `Step11ShipyardFleetManifestIntegrationTest`. Owned by the Fleet/Warden template, not a phasable design doc. |
| 14 | Control Port (`type: control`, `/health/live` + `/health/ready` + `/status` + `/metrics` + `/traces`) | SHIPPED | PACKAGE | 1 / 4 | JVM: `ControlPortHttpIntegrationTest` starts a capability with a control port and a REST adapter backed by a stub API, and calls every route with a real HTTP client: `/health/live` (200 `{"status":"UP"}`), `/health/ready` (200 `UP`, 503 `DEGRADED` once a business adapter stops), `/status` (and 404 when `info: false`), `/metrics` + `/traces` (200 with OTel active, including the trace of a real REST call; 503 when the SDK is not active; 404 when the control port sets `observability.enabled: false`). OTel is active by default under `ikanos serve`, so 200 is the normal answer. There is no bare `/health` or `/ready`. **PACKAGE**: on Linux and macOS, the nightly `test-package` job serves a copy of `serve-http.ikanos.yaml` from the installed package on its own ports and sends real requests to every control route; it checks the engine version on `/status` and that `/metrics` + `/traces` agree with the OTel status `/status` reports ([#608](https://github.com/naftiko/ikanos/issues/608), moved from the native binary in #914). Phase 1 shipped; phases 2–4 (config/reload, logs, lifecycle, debug) modeled in schema but not wired in the engine. Design doc: `archives/control-port.md`. |
| 15 | OTel observability (tracing + Prometheus metrics) | SHIPPED | NONE | 5 / 5 | `ObservabilitySpecIntegrationTest` etc. load in-process without booting a server; no OTLP export driven end-to-end. All 5 roadmap phases (logging facade, tracing, metrics, spec-driven config, dashboarding) shipped; coverage still NONE. Design doc: `archives/opentelemetry-observability.md`. |
| 16 | Reverse tunnel (Ziti) | SHIPPED | NONE | 2 / 6 | `TunnelSocketChannelTest`/`TunnelRouteTableTest`/`TunnelBootstrapTest` are unit-level; no launched capability routes a call through a Ziti network. Phases 1–2 shipped, 3 partial, 4–5 pending. Design doc: `reverse-tunnel-private-network.md`. |
| 17 | MCP exposed auth (OAuth 2.1 / Bearer) | SHIPPED | NONE | no dedicated design doc | `ServerAdapterAuthenticationTest` is unit-level; no launched MCP adapter validates a token end-to-end. Base-spec primitive. |
| 18 | Script step (`type: script`, JS/Python/Groovy) | SHIPPED | PACKAGE | no dedicated design doc | The `scripting-image` workflow serves `.github/e2e/resources/scripting/capability.yml` in the image of the Dockerfile's `scripting` target and calls one MCP tool per language (Python, JavaScript, Groovy), each answering with a value its script computed; the default image must refuse the capability at load ([#748](https://github.com/naftiko/ikanos/issues/748)). In-process: `ScriptStepExecutorTest` and the `ikanos-script-*` module tests. Base-spec primitive. |
| 19 | Import mechanism (`from:` across sections) | SHIPPED | NONE | 3 / 3 | `ImportResolverParameterizedTest` loads specs only; no launched capability uses `from:` imports. All 3 roadmap phases shipped (design doc checklist `[x]`); coverage still NONE. Design doc: `unified-import-mechanism.md`. |
| 20 | OAS import/export | SHIPPED | NONE | 0–1 / 4 | `Oas*IntegrationTest` are in-process round-trips; no end-user CLI/HTTP flow. Phase 1 partial, 2–4 pending. Design doc: `openapi-interoperability.md`. |
| 21 | MCP resources (`McpResource`) | SHIPPED | NONE | 6 / 6 | No launched MCP adapter serves a `resources:` block. Design doc: ITD *MCP Resources & Prompt Templates Support Proposal* (Notion `31b4adce…`) — all 6 roadmap phases shipped. |
| 22 | MCP prompts (`McpPrompt`) | SHIPPED | NONE | 6 / 6 | No launched MCP adapter serves a `prompts:` block. Same design doc as #21 (ITD *MCP Resources & Prompt Templates Support Proposal*) — all 6 roadmap phases shipped. |
| 23 | MCP tool hints (`McpToolHints`) | SHIPPED | NONE | no dedicated design doc | `AggregateIntegrationTest` checks semantics→hints in-process; no launched tool-call asserts hints on the wire. Hints derived from `semantics`, no phasable design doc of their own. Server-level default `hints` (#980): `McpServerHintsIntegrationTest` checks the tool → semantics → server resolution in the in-process `tools/list`. |
| 24 | CLI `serve` command | SHIPPED | PACKAGE | no phasing | Nightly `smoke-tests` runs `ikanos serve` **from the installed jlink package** on 4 OS (REST mock with a real `GET`, outbound HTTPS, control port). `ServeCommandTest` adds JVM-level parsing coverage. Design doc `archives/cli-serve-command.md` (ITD: *CLI serve Command*) is a post-hoc record (PR #460), no phased roadmap. |
| 25 | Embedded library (`StepHandlerRegistry`) | SHIPPED | NONE | no phasing | `EngineStepHandlerOverrideTest` is in-process; not an end-user launch (and partly out of the launched-capability scope). Design doc `embedded-library.md` has a `Delivery` section but no enumerated phases. |
| 26 | Consumed auth — OAuth2 client credentials (token refresh) | PARTIAL | NONE | 0 / 3 | `token-refresh-authentication.md` §12 — client-side flow not implemented (Phase 4 is explicitly out of proposal). |
| 27 | Resilience (retry / timeout / failover) | PARTIAL | NONE | 0–1 / 4 | gap-report §17.3 — Phase 1b partial, rest pending (+1 Adjacent item). Design doc: `resilience-through-resolution-policies.md`. |
| 28 | HTTP cache control | NOT_IMPL | — | 0 / 4 | Out of scope. Design doc: `http-cache-control.md`. |
| 29 | Deterministic flow steps (if/for-each/parallel) | NOT_IMPL | — | no phasing | Out of scope. Design doc `deterministic-flow-steps.md` declares no roadmap section. |
| 30 | gRPC adapter | NOT_IMPL | — | 0 / 6 | Out of scope. 6 milestones planned. Design doc: `grpc-server-adapter.md`. |
| 31 | Webhook adapter | NOT_IMPL | — | 0 / 3 | Out of scope. 3 phases planned. Design doc: `webhook-server-adapter.md`. |
| 32 | mTLS client certificates | NOT_IMPL | — | 0 / 1 | Out of scope. Phase 1 (MVP) planned, blocked on token-refresh refactor; Phase 2 = future/out of proposal. Design doc: `mtls-client-certificates.md`. |
| 33 | MCP logging (`_meta` `logLevel`, `notifications/message`) | SHIPPED | PACKAGE | no dedicated design doc | [#73](https://github.com/naftiko/ikanos/issues/73): MCP 2026-07-28 removed `logging/setLevel` (it answers `404` / `-32601` like any removed method); a request sets `io.modelcontextprotocol/logLevel` in its `_meta` instead. `server/discover` advertises `logging`. A request with a level gets the `notifications/message` of its tool and steps at that level and above (`ExecutionLog`, `McpLogging`), before its response: SSE events over Streamable HTTP (`McpResponseStream`), lines over stdio. No level, no message. An invalid level is `-32602`. Messages name the tool, the step, the operation it calls, an HTTP status and a duration, never an input, a URL, a header, a body or an exception message. JVM: `McpLoggingIntegrationTest` (real HTTP and stdio), `ExecutionLogTest`, `McpLoggingTest`. PACKAGE: the nightly `mcp-logging` feature (`.github/e2e/resources/features/mcp-logging/`). Conformance: `sep-2575-server-no-log-without-loglevel` passes on the everything fixture. Base-spec MCP primitive, no design doc of its own. |
| 34 | MCP tasks (`io.modelcontextprotocol/tasks`) | PARTIAL | NONE | E1 / E4 | E1 slice on branch `feat/durable-execution-e1` (not merged): a tool whose flow declares `semantics.interaction.mode: task`, in a capability with `durability.mode: memory`, returns a SEP-2663 `CreateTaskResult` when the request declares the tasks extension; `tasks/get` and `tasks/cancel` are served, bound to the caller's principal; `io.modelcontextprotocol/tasks` is advertised. A client without tasks is answered synchronously, or with `-32021` when `expectedDurationMs` exceeds the 30 s budget. Input requests inside a task: the task waits in `input_required` with its `inputRequests` and resumes on `tasks/update`, across a restart in `local` (`McpTaskInputIntegrationTest`, on the E3 branch `feat/durable-execution-e3`, not merged). Task status notifications (#1152): `subscriptions/listen` carries `notifications/tasks` for the caller's tasks on Restlet's listen streams, as an SSE stream over HTTP and as lines on stdout over stdio. Not yet: consumed MCP tasks. Evidence: `McpTasksIntegrationTest`, `McpTaskServiceTest`, `McpMultiRoundTripIntegrationTest` (in-process dispatch), `McpTaskNotificationsTest`, `McpTaskNotificationsIntegrationTest` (HTTP), `McpTaskNotificationsStdioIntegrationTest`, `McpDistributedTasksIntegrationTest` (two replicas), and over HTTP on the engine image the nightly `task-notifications` feature (`.github/e2e/resources/features/task-notifications/`). Design doc: `execution-and-resolution-model.md` (internal-docs, `design-docs/runtime/`). |
| 35 | Multi Round-Trip Requests (MRTR) | PARTIAL | NONE | 1 / 2 | Replay-from-start strategy on branch `feat/durable-execution-e1` (not merged): an `elicit` step in `tools/call` or `resources/read` returns an `InputRequiredResult` (`inputRequests` keyed by step path, `elicitation/create` form requests) with an AES-GCM sealed `requestState` bound to the principal, the request digest and a 10-minute expiry; the retry's `inputResponses` resume the steps. The sealing key is `durability.sealingKey` from `binds`, or random per process. `-32021` when the request lacks the elicitation capability. `prompts/get` never asks (prompts run no steps). Over REST, an operation that asks answers `202` with `inputRequests` and a `Location` the caller `POST`s its answers to, replayed under `none` and journal-backed in `memory` and `local` (`RestInputRequestIntegrationTest`, on the E3 branch). Not yet: the journal-backed strategy (an unsafe call before the `elicit`). Sampling and roots input requests: `sample` and `roots` steps ask with `sampling/createMessage` and `roots/list`, only of a client that declares the capability, `-32021` otherwise (#1211; `McpSamplingRootsIntegrationTest`, `ClientRequestsTest`, e2e feature `sampling-roots`). Independent `elicit`, `sample` and `roots` steps are asked in one round, answered in part, and asked again for the rest under the same keys (#1308, #1339; `ElicitationBatchTest`, `McpBatchedInputRequestsIntegrationTest`, `McpMixedInputBatchIntegrationTest`, e2e feature `batched-input-requests`). Polychro rule `ikanos-elicit-after-unsafe-requires-durability` rejects the unsafe case under `none`; under `memory` and `local`, a question after a write is journal-backed on the E3 branch (`McpJournaledRoundTripIntegrationTest`). Evidence: `McpMultiRoundTripIntegrationTest`, `McpRequestStateTest`, `CapabilitySealingKeyTest`, `RestElicitIntegrationTest`. Design doc: `execution-and-resolution-model.md` (internal-docs, `design-docs/runtime/`). |
| 36 | `resultType` field handling (`complete` vs `input_required`) for MRTR | SHIPPED | NONE | 1 / 1 | On branch `feat/durable-execution-e1` (not merged): `McpResultType` carries `complete`, `input_required` and `task`; `tools/call` and `resources/read` produce `input_required` (row #35), `tools/call` produces `task` (row #34); every other handler keeps `complete`. Evidence: `McpRequestModelTest`, `McpMultiRoundTripIntegrationTest`. |
| 37 | Extensions in `ClientCapabilities` / `ServerCapabilities` | SHIPPED | JVM | 2 / 2 | Server half: `ServerDiscoverHandler` emits a `capabilities.extensions` map, populated with `io.modelcontextprotocol/ui` when any tool declares `ui` and `io.modelcontextprotocol/skills` when any skill is declared, merged rather than overwritten (`McpAppsIntegrationTest`, `McpSkillsIntegrationTest`). Client half: `RequestClientCapabilities` reads the per-request `_meta["io.modelcontextprotocol/clientCapabilities"]` for `elicitation`, the tasks extension (rows #34, #35) and the MCP Apps extension, whose absence hides app-only tools (row #39, issue [#922](https://github.com/naftiko/ikanos/issues/922); `McpAppsMetadataTest`, `Step12ShipyardManifestViewIntegrationTest`, in-process boot). |
| 38 | Support for custom headers (consumed/exposed, beyond the fixed MCP header set) | NOT_IMPL | — | no dedicated design doc | Not implemented as a first-class mechanism. Consumed side: arbitrary headers work today only via `inputParameters` with `in: header` (`Resolver.resolveInputParametersToRequest`) — no dedicated "custom headers" block. Exposed side: `McpHeader` is a closed enum of protocol-reserved headers and `ForwardConfig.trustedHeaders` only allowlists forwarding, neither lets a spec author declare arbitrary custom headers on responses. Base-spec primitive, no design doc of its own. |
| 39 | MCP Apps (`ui://` views, `_meta.ui`, SEP-1865) | SHIPPED | JVM | 3 / 3 | Phase 1: tool `ui` (`resourceUri`, `visibility`) → `_meta.ui` in `tools/list`, resource `ui` (CSP, permissions, `domain`, `prefersBorder`) → `_meta.ui` in `resources/list` and `resources/read`, `extensions` advertisement, load-time view validation (`McpAppsIntegrationTest`, in-process dispatch). Phase 2: app-only tools (`visibility` without `model`) are listed only for a request that declares the `io.modelcontextprotocol/ui` extension with the view type in `mimeTypes` (a list that depends on the client is `cacheScope: private`); `tools/call` stays unfiltered (`McpAppsIntegrationTest`, `McpAppsMetadataTest`). Phase 3: tutorial Step 12 (`step-12-shipyard-manifest-view.yml`, view in `tutorial/shared/views/manifest`), booted in-process against Microcks by `Step12ShipyardManifestViewIntegrationTest` and served by `validate-tuto-examples.yml`. Rendering in a real host is checked by hand with the tutorial, not in CI. Phase 1: issue [#787](https://github.com/naftiko/ikanos/issues/787); phases 2 and 3: issue [#922](https://github.com/naftiko/ikanos/issues/922). |
| 40 | MCP client adapter (`consumes: type: mcp`, stateless Streamable HTTP, `tools/call`) | PARTIAL | JVM | 2 / 4 | Phases 0 (publish `outputSchema` / `structuredContent`, PR [#773](https://github.com/naftiko/ikanos/pull/773)) and 1 shipped: `McpClientAdapter` with body selection, `discovery: verify`, output validation, trace propagation, and the `ikanos-mcp-consumes-endpoint-https` / `ikanos-mcp-consumed-tool-hints` Polychro rules. `McpClientAdapterIntegrationTest` boots a publisher capability and a consumer capability on free ports and drives an Ikanos-to-Ikanos composition over real HTTP, in-process on the JVM. On the E3 branch `feat/durable-execution-e3` (not merged): upstream tasks waited on inside a journaled run, and composite elicitation, an upstream's questions passed through to the caller when the consumed tool declares `mayElicit: true` (`McpCompositeElicitationIntegrationTest`). Reference capability: `schemas/examples/capability-mcp-client.yml`. Phase 2 (`ikanos import mcp`) and phase 3 (legacy stateful upstreams, `resources/read`, binary content) pending. Design doc: `mcp-client-adapter.md`, issue [#781](https://github.com/naftiko/ikanos/issues/781). |
| 41 | Agent Skills over MCP (`skills` on `type: mcp`, SEP-2640) | SHIPPED | JVM | 3 / 3 | Steps 1, 2 and 3 shipped: `skills/list`, `skills/get`, `skill://` reads through `resources/read`, `SKILL.md` entries in `resources/list`, `io.modelcontextprotocol/skills` advertised in `server/discover`, generated `SKILL.md` frontmatter, startup snapshot with `sha256` digests and publication rules, `resources/directory/read` with `directoryRead: true`, relative `file:///./` locations, load warnings for `allowed-tools` and for skills with no authored body or instruction files, and the `ikanos-mcp-skill-allowed-tools` Polychro rule. `McpSkillsIntegrationTest` covers every method through in-process dispatch (HTTP and stdio); `Step8`, `Step10` and `Step11` tutorial tests boot the MCP server and call `skills/list` / `skills/get` over real HTTP against Microcks; `Step8` also reads the authored `fleet-ops` workflow. The `mcp-skills-conformance` workflow runs the official SEP-2640 server scenarios (enumeration, manifest, directory) against a fixture. Step 3 removed `type: skill` (#11): it now fails at load with a migration message. Design doc: `memos/technical/skills-over-mcp.md`, issue [#898](https://github.com/naftiko/ikanos/issues/898). |
| 42 | SQL client adapter (`consumes: type: sql`, JDBC procedures) | SHIPPED | JVM | 4 / 4 | Read statements ([#1051](https://github.com/naftiko/ikanos/issues/1051)), stored procedures with `OUT`/`INOUT` parameters ([#1052](https://github.com/naftiko/ikanos/issues/1052)) writes, one transaction per call with `maxAffectedRows` ([#1053](https://github.com/naftiko/ikanos/issues/1053)), and the start-up check, `discovery: verify | off` ([#1054](https://github.com/naftiko/ikanos/issues/1054)) shipped: the MVP blocks of the memo: `SqlClientAdapter` with named bind variables, the `{rows, rowCount}` row document, SQLState-to-status mapping, JDBC URL hardening, and the `ikanos-sql-no-inline-credentials` / `ikanos-sql-no-url-credentials` / `ikanos-sql-statement-read-only` / `ikanos-sql-placeholders-bound` / `ikanos-sql-stored-procedure-read-only` / `ikanos-sql-stored-procedure-parameters` / `ikanos-sql-write-statement` / `ikanos-sql-write-exposure` Polychro rules. `SqlClientAdapterTest`, `SqlStoredProcedureTest`, `SqlWriteTest` and `SqlDiscoveryTest` run against in-process HSQLDB; `SqlClientAdapterIntegrationTest` boots a capability on SQLite and calls it over real HTTP. Reference capability: `schemas/examples/capability-sql-client.yml`. Cloud logins (`connection.authentication`: `awsCredentialChain`, `gcpIam`, `azureEntra`, [#1632](https://github.com/naftiko/ikanos-mcp-framework/issues/1632)) in the optional `ikanos-sql-iam-aws` / `-gcp` / `-azure` modules, with the `ikanos-sql-cloud-login-tls` rule: `SqlTokenLoginPostgresIntegrationTest` signs in to an embedded PostgreSQL over TLS with tokens that expire, `SqlTokenDataSourceTest` checks what the four drivers send over TLS to a stand-in server of their database, `SqlTokenDriverTlsTest` does it for the oldest accepted and the bundled version of each, with every accepted TLS mode and trust setting, `GcpSqlLoginPackagedIT` runs the built `ikanos.jar` with a login module up to a query on a real PostgreSQL, `SqlTokenDriverTest` and `SqlTokenTargetTest` check the driver versions and settings accepted, and each module's test asks a stand-in token endpoint; no live cloud database is tried. Not yet: PostgreSQL and SQL Server in CI, and the to-assess blocks (default schema, shared connection, multiple result sets, `ikanos import sql`). Epic [#1055](https://github.com/naftiko/ikanos/issues/1055). |
| 44 | S3 client adapter (`consumes: type: s3`, AWS S3 and S3-compatible object stores) | SHIPPED | JVM | no phasing | `get`, `head`, `put`, `delete`, `list`, `presignGet` and `presignPut` on one bucket, with `endpoint` and `pathStyle` for S3-compatible services, SigV4 with static keys or the AWS credential chain ([#1550](https://github.com/naftiko/ikanos/issues/1550)). `S3ClientAdapter` in the optional `ikanos-client-s3` module (AWS SDK for Java v2), key placeholder checks, buffered objects under `maxSize`, S3-error-to-status mapping, and the `ikanos-s3-no-inline-credentials` / `ikanos-s3-write-exposure` Polychro rules. `S3ClientSchemaValidationTest` covers the schema; `S3ClientAdapterTest` checks the requests on the wire against an in-process stub (path style, SigV4, no `aws-chunked` body, no checksum trailer) and presigned URLs against the AWS endpoint; `S3ClientMinioIntegrationTest` boots a capability on MinIO in Testcontainers (CI only) and goes through MCP tools, a REST operation and presigned URLs. Reference capability: `schemas/examples/capability-s3-client.yml`. Not yet: streaming of large objects ([#1100](https://github.com/naftiko/ikanos/issues/1100)), multipart upload, a live AWS run in CI. |

> **Note on the `Phases` column.** A numeric count `delivered / total` is the *delivered / total*
> phases declared in the design doc's roadmap; ranges (e.g. `0–1 / 4`) mean a phase is partially
> delivered. When no count applies the cell carries an explicit label — `no phasing` (a design doc
> exists but declares no phased roadmap), `no dedicated design doc` (base-spec engine primitive with
> no design doc of its own, covered only by the generic capability spec), or `unverified` (a phased
> design doc exists but its delivered-count has not been reconciled). Design doc existence was checked
> against **both** the local disk and the Notion ITD database. This is a coarse indicator — to
> recheck a value, read the design doc's Roadmap section directly. Keep the count in sync on every PR
> that ships a phase.

---

## How to launch — strategy by category

Not test designs — the right question per category when writing the family-A tests. The launch
vector should be **the lightest of the two** by default (`ikanos serve` from the installed package),
reserving **Docker** for the cases where the full packaging matters.

**Generic package-path harness** (applies to most JVM→PACKAGE upgrades): the pattern already
exists in the nightly `smoke-tests` job — start `ikanos serve <fixture>.yml` as a subprocess from the
installed package (or `docker run ikanos …`), wait for the port, drive the adapter with a real HTTP
client, assert, then tear down. The package regression guards do exactly this for the REST and
control ports; extending them to other adapters/features mostly means **adding fixtures and real
client calls**, not building the harness from scratch. The existing tutorial fixtures and Microcks
backend are reusable as-is — only the **launch path** changes from in-process JVM to the package.

- **Aggregates** (#9): `step-9-shipyard-aggregates.yml` exists — needs a launched test (start with JVM-level `Step9…` to reach parity, then a PACKAGE variant).
- **Control port** (#14): done in [#608](https://github.com/naftiko/ikanos/issues/608), see row #14. The same pattern (a copy of the fixture on its own ports, real requests with `curl`) fits the MCP port below.
  Its first run, on the former native binary, found [#855](https://github.com/naftiko/ikanos/issues/855) (routed `ServerResource`s missing from `reflect-config.json`); that class of bug went away with the native binary (#914).
- **OTel** (#15): launch a capability with a control port; assert `/metrics` returns Prometheus data and `/traces` returns the ring buffer; OTLP export against an in-process collector for enrichment.
- **Reverse tunnel** (#16): Ziti needs a live controller — not feasible in a plain test. First step: a contract test through a stubbed `Tunnel` (`TunnelSocketChannelTest` already runs the Restlet client over one, below the capability); true PACKAGE e2e requires a Ziti sandbox (CI/nightly only).
- **MCP auth** (#17): launch an MCP adapter with `authentication: bearer`/`oauth2`; drive with/without a valid token; assert 401 / 200.
- **Script step** (#18): done in [#748](https://github.com/naftiko/ikanos/issues/748), see row #18.
- **Imports** (#19): a fixture split across files using `from:`; launch the composed capability; assert all tools resolve.
- **CLI serve** (#24): already exercised at package level by the nightly package regression guards — the same subprocess pattern is the PACKAGE vector to reuse for the other adapters.
- **MCP resources / prompts** (#21/#22): extend a fixture with `resources:` / `prompts:`; launch; call `resources/*` / `prompts/*`.
- **Request body variants** (#7): add a Microcks operation accepting `x-www-form-urlencoded`; launch a capability that posts to it.
- **Consumed auth digest** (#5): basic and apikey are covered; digest waits for the engine to answer the 401 challenge ([#1129](https://github.com/naftiko/ikanos/issues/1129)), then add its tests back to the `consumed-auth` feature.

---

## Family-A gaps — blocking for #578 done criterion

Two sub-types: **(A0)** lift an existing JVM-partial feature to PACKAGE (cheap), and **(A1)** create
a first end-user test for a NONE feature.

| Priority | Type | Gap | Effort |
|---|---|---|---|
| 🔴 High | A1 | Aggregates launched test (Step 9 missing) | Low — fixture exists |
| ✅ Done | A1 | Control port endpoints — real HTTP on every control route, on the JVM and on the installed package ([#608](https://github.com/naftiko/ikanos/issues/608)) | — |
| 🔴 High | A1 | MCP resources end-to-end | Low — extend fixture |
| 🔴 High | A1 | MCP prompts end-to-end | Low — extend fixture |
| ✅ Done | A1 | Script step launched — Python, JavaScript and Groovy in the `scripting` image ([#748](https://github.com/naftiko/ikanos/issues/748)) | — |
| 🟠 Medium | A1 | MCP adapter auth (bearer/OAuth2.1) | Medium |
| 🟠 Medium | A1 | Import mechanism launched | Medium |
| 🟠 Medium | A0 | **Extend the package smoke** (`serve-http` fixture) to drive the **MCP** adapter at package level — the fixture already declares a skills-only MCP port (formerly the Skill port) that is never probed; follow the control port pattern ([#608](https://github.com/naftiko/ikanos/issues/608)) | Medium — fixture exists, add a real client call |
| 🟡 Low | A1 | OTel via control port (`/metrics` + `/traces`) | Low |
| 🟡 Low | A1 | Consumed auth digest (basic / apikey done) | Low |
| 🟡 Low | A1 | Request body form-urlencoded / text / raw (multipart and binary done in [#1044](https://github.com/naftiko/ikanos/issues/1044)) | Medium |
| ⬜ Special | A1 | Reverse tunnel (Ziti) — contract test first, sandbox e2e later | High |

---

## Family-B — enrichment backlog (sub-features, non-blocking)

| Feature | Covered today | Missing sub-features |
|---|---|---|
| Package launch path (per feature) | REST, Control and CLI (`create`/`validate`/`serve`) at package level via the package regression guards | PACKAGE coverage for the **MCP** adapter and advanced features — extend the existing `serve-http` smoke fixture per adapter |
| Consumed auth | bearer | basic, apikey, digest |
| MCP tool hints | semantics→hints (in-process) | hints on the wire in `tools/list` |
| OTel | in-process span/metric creation | OTLP export, W3C propagation over HTTP |
| Script step | JavaScript, Python and Groovy, launched in the `scripting` image | dependency pre-evaluation |
| Control port | lifecycle | `/metrics`, `/traces`, `/status`, `/logs`, scripting endpoint |
| Aggregates | ref resolution / hints override (in-process) | multi-adapter reuse via `step-9` launched |
| OAS interoperability | import/export round-trip (in-process) | CLI `import-openapi` / `export-openapi` end-to-end |

---

## Limitations of this tracker

1. **Design doc inventory cross-checked against Notion ITD (2026-06-23).** Both the local disk (`internal-docs/design-docs/` + `internal-docs/archives/`) and the ITD Notion database (`2e14adce-3d02-8063-8426-eec9aedf3a5e`) were queried. Several features carry a design doc that lives only in Notion or only in `archives/` (e.g. #11 *Agent Skills Support*, #21/#22 *MCP Resources & Prompt Templates*, #24 *CLI serve Command*). Residual caveat: the ITD listing was read by `Doc name`; a design doc filed under an unexpected title could still be missed.

---

## Changelog

| Date | Change |
|---|---|
| 2026-12-24 | Added row #44 for the S3 client adapter (`consumes: type: s3`), [#1550](https://github.com/naftiko/ikanos/issues/1550). Row #43 is the file client adapter of [#74](https://github.com/naftiko/ikanos/issues/74). |
| 2026-12-09 | Row #18 (script step) moved from NONE to PACKAGE ([#748](https://github.com/naftiko/ikanos/issues/748)): the `scripting-image` workflow runs a Python, a JavaScript and a Groovy script step in the image of the Dockerfile's `scripting` target. |
| 2026-11-12 | Row #42: start-up check shipped in [#1054](https://github.com/naftiko/ikanos/issues/1054); the four MVP blocks are in. |
| 2026-11-12 | Row #42: writes shipped in [#1053](https://github.com/naftiko/ikanos/issues/1053). |
| 2026-11-12 | Row #42: stored procedures shipped in [#1052](https://github.com/naftiko/ikanos/issues/1052). |
| 2026-12-04 | Row #33 (MCP logging) moved to SHIPPED and PACKAGE ([#73](https://github.com/naftiko/ikanos/issues/73)): per-request `_meta` `logLevel`, `notifications/message` on the request's own stream, the `logging` capability in `server/discover`, the nightly `mcp-logging` feature. |
| 2026-11-19 | Row #5 (consumed auth) moved from NONE to PACKAGE for basic and apikey: the nightly `consumed-auth` feature launches the engine image against an authenticating proxy, each scheme as a correct / wrong-credentials pair. Digest stays uncovered until the engine answers the 401 digest challenge ([#1129](https://github.com/naftiko/ikanos/issues/1129)). |
| 2026-11-12 | Added row #42 for the SQL client adapter (`consumes: type: sql`), read statements shipped in [#1051](https://github.com/naftiko/ikanos/issues/1051). |
| 2026-11-09 | [#914](https://github.com/naftiko/ikanos/issues/914) dropped the GraalVM native binary: the NATIVE coverage level becomes PACKAGE (the installed jlink package or the Docker image). The nightly `smoke-tests` now calls `publish-cli-packages.yml`; the control port guard ([#608](https://github.com/naftiko/ikanos/issues/608)) moved there (Linux and macOS), and the fixtures moved to `package-regression/`. Rows #10, #14 and #24 are PACKAGE. |
| 2026-11-03 | Rows #34–#37 updated for the durable execution E1 slice on branch `feat/durable-execution-e1` (not merged): MCP tasks on `memory` durability, MRTR replay-from-start on `tools/call` and `resources/read` with a `binds`-sourced sealing key, `resultType: input_required` and `task`, per-request client capabilities. These rows are the trackers #34–#36 cited by the durable execution memo. |
| 2026-10-29 | Row #11 marked removed: step 3 of [#898](https://github.com/naftiko/ikanos/issues/898) deleted the `type: skill` adapter, its schema definitions and `SkillIntegrationTest`; `type: skill` now fails at load with a migration message. Added the `REMOVED` delivery status. Row #41 moved to SHIPPED, 3 / 3. The native fixture's skill port became a skills-only MCP adapter, so the A0 and Family-B native items now name MCP and Control only. |
| 2026-10-29 | Row #41 moved to 2 / 3 (step 2 of [#898](https://github.com/naftiko/ikanos/issues/898)): `resources/directory/read`, the `allowed-tools` and low-value skill warnings, authored tutorial skills, and the official SEP-2640 conformance scenarios in CI. |
| 2026-10-28 | Added row #41 for Agent Skills over MCP (step 1 of [#898](https://github.com/naftiko/ikanos/issues/898)). Row #11 marked deprecated: the tutorial skill tests moved to the MCP adapter, leaving `SkillIntegrationTest` as its only evidence. Row #37 now notes the Skills extension advertisement and the `extensions` merge fix. |
| 2026-10-19 | Row #14 (Control Port) moved from NONE to NATIVE: `ControlPortHttpIntegrationTest` covers every control route over real HTTP on the JVM, and the nightly `test-binary` job checks them on the native binary ([#608](https://github.com/naftiko/ikanos/issues/608)). Corrected the `/metrics` + `/traces` expectation: OTel is active by default, so they answer 200; 503 only when the SDK is not active, 404 when observability is disabled on the control port. |
| 2026-08-12 | Added rows #33–#38 for six MCP protocol gaps not yet implemented: MCP logging (`logging/setLevel` / `notifications/message`), MCP tasks (`io.modelcontextprotocol/tasks`), Multi Round-Trip Requests (MRTR), the `resultType` field (`complete` vs `input_required`) for MRTR, extensions in `ClientCapabilities`/`ServerCapabilities`, and first-class support for custom headers. All confirmed absent via grep against `McpCallHandlersFactory`, `ServerDiscoverHandler`, every `McpCallHandler.handle()` (`resultType` hardcoded to `complete`), `McpHeader`, and `ForwardConfig`. |
| 2026-06-26 | **#594 native HTTP-serve fix MERGED** (PR [#596](https://github.com/naftiko/ikanos/pull/596), on `main` 2026-06-25): blocker lifted. Updated the #594 callout and rows #10/#11/#14 from "gated/pending merge" to "unblocked". Specified the first real-HTTP native control-port smoke (`GET /health/live` → `{"status":"UP"}` on control port `9619`) as a handoff (issue [#608](https://github.com/naftiko/ikanos/issues/608)) — agents may not edit `.github/workflows/`. Refreshed Family-A (control-port A1, MCP/Skill A0) and the Control-port launch strategy. Closes audit [#590](https://github.com/naftiko/ikanos/issues/590). |
| 2026-06-25 | Recorded the native HTTP-serve dependency on [#594](https://github.com/naftiko/ikanos/issues/594): the #581 native smoke is a **TCP-probe only**, so real-HTTP native e2e of the REST / Skill / Control adapters is **gated on #594** (OPEN, fix on branch `fix/native-jetty-reflect-config` `636a00e2`, fixture `serve-rest-mock.ikanos.yaml`). Qualified rows #10/#11/#14, the Control-port launch strategy (parked `ControlPortNativeIT` scaffold), and Family-A A0. Facts verified read-only via the `crawler` agent. |
