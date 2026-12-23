# AsyncAPI `mcp` binding
## A draft binding for event types served through the MCP Events extension

**Status**: Draft of this project, `bindingVersion` `0.1.0`. Not submitted to the AsyncAPI bindings repository yet.

**MCP protocol**: revision `2026-07-28`, with the MCP Events extension (SEP-3415, `io.modelcontextprotocol/events`)

**Produced by**: `ikanos export asyncapi`, and `GET /events/asyncapi` on the control port (`AsyncApiExport`)

**Tracking**: [#1493](https://github.com/naftiko/ikanos/issues/1493)

---

An MCP server that offers the Events extension lists its event types with `events/list`. A client reads them by `poll`, by `stream` (a push over the MCP connection), or by `subscribe` with a webhook callback, signed with Standard Webhooks. AsyncAPI 3.1 describes channels, messages and operations, but it has no field for the subscription arguments, for the delivery modes, or for the envelope around each event. This binding carries them.

## How an event type maps to AsyncAPI

| MCP Events | AsyncAPI 3.1 |
|---|---|
| The server | A server with `protocol: mcp`, `protocolVersion: 2026-07-28` |
| An event type `<name>` | A channel with `address: <name>` |
| Its `payloadSchema` | The `payload` of the channel's message: the event's `data` |
| The server sending its events | An operation with `action: send` on the channel |
| Its `inputSchema` (subscription arguments) | `bindings.mcp.arguments` of the channel |
| Its delivery modes | `bindings.mcp.deliveryModes` of the operation |
| The envelope (`eventId`, `name`, `timestamp`, `data`, `_meta`) | `bindings.mcp.envelope` of the message |

## Server binding object

| Field | Type | Description |
|---|---|---|
| `extension` | string | The extension identifier: `io.modelcontextprotocol/events`. |
| `protocolVersion` | string | The MCP protocol revision that carries the extension. |
| `bindingVersion` | string | `0.1.0`. |

## Channel binding object

| Field | Type | Description |
|---|---|---|
| `arguments` | Schema object | The event type's `inputSchema`: the arguments a subscriber gives to `poll`, `stream` or `subscribe`. |
| `scopes` | [string] | The OAuth scopes a subscriber's token needs, when the server restricts the type. |
| `bindingVersion` | string | `0.1.0`. |

## Operation binding object

| Field | Type | Description |
|---|---|---|
| `deliveryModes` | [string] | Of `poll`, `push` (a stream over the connection) and `webhook`. |
| `bindingVersion` | string | `0.1.0`. |

## Message binding object

| Field | Type | Description |
|---|---|---|
| `envelope` | Schema object | The object each event arrives in: `eventId`, `name` (the channel address), `timestamp` (RFC 3339), `data` (the message payload) and an optional `_meta`. |
| `webhookHeaders` | [string] | The headers of a webhook delivery: `webhook-id`, `webhook-timestamp`, `webhook-signature` (Standard Webhooks) and `X-MCP-Subscription-Id`. |
| `bindingVersion` | string | `0.1.0`. |

## Versions

SEP-3415 puts no version on the wire: an event type evolves additively, and a breaking change ends its subscriptions with an `Unsupported` error whose `data.reason` is `schema_changed`. Ikanos keeps the contract's version in the `x-ikanos-contract` extension of the message (`ref`, `kind`, `version`, or `source` for a direct route), and `ikanos validate --baseline` checks it against the previous release. `ikanos export asyncapi` reads the file without its imports: an event whose contract lives in an imported aggregate gets an open payload and no `kind`, and a `version` only when the exposed event declares one, with a warning; the control port's `GET /events/asyncapi` has them resolved.

## Example

```yaml
asyncapi: 3.1.0
info:
  title: Voyages
  version: 0.0.0
defaultContentType: application/json
servers:
  shipyard:
    host: localhost:3001
    protocol: mcp
    protocolVersion: 2026-07-28
    bindings:
      mcp: { extension: io.modelcontextprotocol/events, protocolVersion: 2026-07-28, bindingVersion: 0.1.0 }
channels:
  shipyard.departures:
    address: shipyard.departures
    messages:
      shipyard.departures: { $ref: "#/components/messages/shipyard.departures" }
    bindings:
      mcp:
        arguments: { type: object, properties: { imo: { type: string, description: Only this ship } } }
        bindingVersion: 0.1.0
operations:
  shipyard.departures:
    action: send
    channel: { $ref: "#/channels/shipyard.departures" }
    bindings:
      mcp: { deliveryModes: [poll, push, webhook], bindingVersion: 0.1.0 }
components:
  messages:
    shipyard.departures:
      name: shipyard.departures
      summary: A ship left its berth
      payload: { type: object, properties: { imo: { type: string } }, required: [imo] }
      x-ikanos-contract: { ref: voyages.ship-departed, kind: translated, version: "2.1" }
```

## Open questions

- Whether `push` should be named `stream`, as the SEP's method is.
- Whether the envelope belongs in the message binding or in the message's `headers`.
- Whether a version field belongs in the binding once the SEP settles on schema evolution.
