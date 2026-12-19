<img src="https://naftiko.github.io/docs/images/logos/logo_ikanos_horizontal.png" width="300">

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](https://www.apache.org/licenses/LICENSE-2.0)
[![Coverage](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/naftiko/ikanos-mcp-framework/badges/main/ikanos-coverage.json)](https://github.com/naftiko/ikanos-mcp-framework/actions/workflows/quality-gate.yml)
[![Quality Gate](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/naftiko/ikanos-mcp-framework/badges/main/ikanos-quality-gate.json)](https://github.com/naftiko/ikanos-mcp-framework/actions/workflows/nightly-quality-gate.yml)
[![Bugs](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/naftiko/ikanos-mcp-framework/badges/main/ikanos-bugs.json)](https://github.com/naftiko/ikanos-mcp-framework/actions/workflows/nightly-quality-gate.yml)
[![Trivy](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/naftiko/ikanos-mcp-framework/badges/main/ikanos-trivy.json)](https://github.com/naftiko/ikanos-mcp-framework/actions/workflows/nightly-quality-gate.yml)
[![Gitleaks](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/naftiko/ikanos-mcp-framework/badges/main/ikanos-gitleaks.json)](https://github.com/naftiko/ikanos-mcp-framework/actions/workflows/nightly-quality-gate.yml)

**Ikanos** is the open source **Declarative MCP Framework**. Instead of coding an MCP server, you declare it in YAML: the tools, resources, prompts and Agent Skills your agents see, and the data and APIs you already own behind them. Ikanos serves it, governed and right-sized for each agent job, and serves the same contract as REST.

Under the hood, the Ikanos **Capability Engine** takes a **Capability Spec** as input and runs it as written, with no code to generate or compile. The spec is the integration: that is **Spec-Driven Integration**.

<img src="https://naftiko.github.io/docs/images/technology/architecture_capability.png" width="700">

Each Capability Spec is one YAML file that describes one **capability**: the slice of your business a single agent job needs, say *answering a customer's billing question* from your billing system and CRM, *triaging a support ticket* across your helpdesk and issue tracker, or *preparing a renewal call* from usage and contract data.

Build one capability per agent job, so each agent gets exactly the tools and context its task calls for and nothing more. Its keywords are the three parts of the diagram above, plus one for configuration:

- **`consumes`**: the sources you already have, which are HTTP APIs, gRPC, GraphQL and Smithy services, SQL databases over JDBC, and upstream MCP servers, with Bearer, API key, Basic, Digest or OAuth 2.0 authentication. Ikanos structures their responses into clean JSON.
- **`aggregates`**: the flows you define once as domain functions, composing and orchestrating calls across consumed sources, then reuse from every adapter and from other flows:
  - **Steps**: `steps` run in the order they are written. A step is a `call` to a consumed operation or another flow, a `lookup` in a previous result, or a `script`, and each one reads the outputs of the steps before it.
  - **Conditions**: `onlyIf` skips a step when its guard does not hold, and `choice` takes `then` or `else` according to its `if`. Both read a plain name or a [CEL](https://cel.dev) expression, such as `order.total > 1000`.
  - **Loops**: `forEach` runs its `do` steps for each of the `items` (a list name or a CEL expression), named `as` a variable, up to a `limit`.
  - **Parallel tracks**: `parallel` runs its `tracks` side by side and joins them before the next step.
  - **Early exit**: `successCriteria` decides what a step's result means, and `end` stops the flow as soon as it has its answer.
  - **Elicitation**: `elicit` pauses the flow to ask the caller for input, as a `form` of `fields` or a `url` to open, over MCP or REST, then carries on with the answer.
  - **Durability**: a long flow runs as an MCP task that pushes status changes and, with a durability `mode` on the Control port, survives a restart and resumes from its last completed step: `memory`, `local` (embedded H2) or `distributed` (PostgreSQL shared across replicas).
- **`exposes`**: the unified contract served instantly to AI agents, web apps, and partners over several protocols at once: MCP (tools, resources, prompts, Agent Skills, MCP Apps, Server Cards), REST, and Control, each of which can serve HTTPS itself with a `tls` block.
- **`binds`**: the secrets and settings the capability needs, such as tokens and API keys, injected from a file or the environment so the YAML never holds them.

Ikanos is effectively an agentic workflow engine whose flows run as long-lived MCP tasks, survive a restart with durable execution shared across replicas on PostgreSQL, and can pause to ask the caller for input. One source of truth, many audiences, no code to write or compile.

---

## Hello, agent

A complete MCP server in a dozen lines. It serves one MCP tool, with no upstream API and no code:

```yaml
ikanos: "1.0.0-beta12"

capability:
  exposes:
    - type: mcp
      port: 3001
      namespace: hello
      description: "Hello, agent"
      tools:
        say-hello:
          description: "Greet someone by name"
          inputParameters:
            name:
              type: string
              required: true
              description: "Who to greet"
          outputParameters:
            message:
              type: string
              value: "Hello, {{name}}!"
```

Save it as `hello.yml`, start it with the steps in [Installation](https://shipyard.naftiko.io/ikanos/latest/installation/), and point any MCP client at `http://localhost:3001`. The agent sees a `say-hello` tool and calls it. Replace the literal `value` with a `call` to a consumed API when you are ready: the [Context engineering tutorial](https://shipyard.naftiko.io/ikanos/latest/tutorials/track-1-context-engineering/) walks through it.

---

## What that means for *you*

- :robot: **You're building AI agents** — give agents governed MCP tools and Agent Skills without writing handlers, and send the model exactly the context a task needs. → [Context engineering tutorial](https://shipyard.naftiko.io/ikanos/latest/tutorials/track-1-context-engineering/)
- :electric_plug: **You own a sprawl of APIs, microservices, or a monolith** — put a clean, governed contract in front of messy or legacy endpoints. → [API reusability tutorial](https://shipyard.naftiko.io/ikanos/latest/tutorials/track-2-api-reusability/)
- :bricks: **You want one source of truth for every client** — write the domain once and serve it as REST and MCP from the same spec. → [Use cases](https://shipyard.naftiko.io/ikanos/latest/concepts/use-cases/)

See **[Who is it for?](https://shipyard.naftiko.io/ikanos/latest/concepts/who-is-it-for/)** for the full persona map.

---

## Key features at a glance

| Feature | Description |
|---|---|
| **Declarative MCP Framework** | MCP servers declared, not coded: one Capability Spec per agent job, written entirely in **YAML** with `consumes`, `aggregates`, `exposes` and `binds`, and run as written by the Capability Engine (Spec-Driven Integration). Linted by embedded [Polychro](https://github.com/naftiko/polychro-spec-linter) |
| **Consume Anything You Own** | **HTTP** APIs, **gRPC**, **GraphQL**, **Smithy**, **SQL** databases over JDBC and upstream **MCP servers**, with Bearer, API key, Basic, Digest or **OAuth 2.0** authentication |
| **Data Format Conversion** | Protobuf, XML, YAML, CSV, TSV, PSV, Avro, HTML, Markdown → JSON, plus byte-faithful binary |
| **Templating & Querying** | Mustache templates, JSONPath expressions and CEL expressions to map, filter, select and decide on the data an agent needs |
| **Workflow Engine** | Reusable flows with **conditions**, **parallel** tracks, **forEach** loops, **choice** branches and early exit; they pause to **ask the caller** for input; **durable execution** as **MCP tasks** that survive a restart, resume on another replica and push status changes |
| **Inline Scripting** | Sandboxed JavaScript, Python, or Groovy steps via GraalVM |
| **Multi-Protocol Servers** | Serve one capability as **MCP** (tools, resources, prompts, Agent Skills, MCP Apps, Server Cards), **REST**, and **Control**, over **HTTPS** with a `tls` block |
| **OpenAPI Interoperability** | Import Swagger 2.0, OAS 3.0/3.1; export REST adapters as OpenAPI |
| **Secure by Design** | Secrets and settings injected with `binds` from a file or the environment, never written in the YAML; OAuth 2.1 for exposed MCP servers |
| **Cloud-Native Operations** | Open Telemetry tracing and RED metrics, Prometheus scrape, health probes, single Docker image |
| **AI Native** | Coding agents already know Ikanos YAML, structured tool output, hints derived from domain semantics, one right-sized capability per agent job |

For the full feature list see [Features](https://shipyard.naftiko.io/ikanos/latest/features/).

---

## What it is not

- **Not a code generator.** No source files are produced. The spec is the artifact and the runtime contract.

---

## Continue reading

- [Installation](https://shipyard.naftiko.io/ikanos/latest/installation/) — install with the installer script or Docker
- [Use Cases](https://shipyard.naftiko.io/ikanos/latest/concepts/use-cases/) — typical integration scenarios
- [Specification](https://shipyard.naftiko.io/ikanos/latest/spec/) — the full reference for every keyword
- [Linting Guide](https://shipyard.naftiko.io/ikanos/latest/guide/linting/) — pair Ikanos with Polychro
- [Releases](https://shipyard.naftiko.io/ikanos/latest/releases/) — versions, dates, and support windows
- [Roadmap](https://shipyard.naftiko.io/ikanos/latest/roadmap/) — what's coming before 1.0 GA

<img src="https://naftiko.github.io/docs/images/navi/navi_hello.svg" width="50">
