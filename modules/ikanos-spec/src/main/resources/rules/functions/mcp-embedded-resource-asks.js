/**
 * Polychro rule function: mcp-embedded-resource-asks
 *
 * Reports a prompt message, or an item of a tool's declared `content` (#1214), of an exposed MCP
 * adapter that embeds, by a literal URI, a resource whose steps may ask the caller for input
 * (#1307). The questions of a resource belong to a read of that resource, which neither the
 * rounds of a `prompts/get` nor a tool result built after the tool ran carry, so the engine
 * refuses to load the adapter (`McpServerAdapter.requireEmbeddedResourcesThatDoNotAsk`).
 * This function decides as the engine does:
 *
 *   - a URI with a {{arg}} placeholder is only known at render time, and a `skill://` URI is
 *     served from the skills snapshot: neither is checked;
 *   - the resource is the first one of the adapter, in declared order, that serves the URI, as
 *     `McpServerAdapter.resourceElicitationModes` picks it: a static resource (`location`) whose
 *     URI is the URI or a parent of it never asks; a dynamic resource whose URI, or URI template
 *     with {param} parts, matches it asks when its `call:` or its steps may ask;
 *   - a unit may ask (`Elicitation.modes`) when it has an `elicit`, `sample` or `roots` step
 *     (#1211), at any depth of its steps (`steps`, `tracks`, `then`, `else`, `do`), or calls,
 *     with its `call:` or the `what` of a `call` step, a consumed MCP tool declared
 *     `mayElicit`, `maySample` or `mayListRoots: true`, or a flow that may ask.
 *
 * Walks both `capability.*` and root-level sections (shared section documents). A namespace
 * imported from another document is out of reach of a single-document lint and is skipped.
 * Keyed maps and arrays are both accepted.
 */
const SKILL = "skill://";
const TEMPLATE_VARIABLE = /\{([a-zA-Z0-9_]+)\}/g;

export default function mcpEmbeddedResourceAsks(targetVal) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const model = buildModel(targetVal);
  const results = [];
  for (const { adapter, path } of model.adapters) {
    for (const [key, tool] of entries(adapter.tools)) {
      if (!tool || !Array.isArray(tool.content)) {
        continue;
      }
      // A tool written as a list carries its name in `name`
      const name = typeof tool.name === "string" ? tool.name : key;
      tool.content.forEach((item, position) => {
        if (!item || typeof item !== "object"
          || !literalUriMayAsk(model, adapter, item.resource)) {
          return;
        }
        results.push({
          message: "MCP tool '" + name + "' embeds resource '" + item.resource
            + "', which may ask for input (elicit): a tool result cannot ask for it. The adapter"
            + " fails to load: embed a resource that does not ask, or ask in the tool's steps.",
          path: [...path, "tools", key, "content", position, "resource"],
        });
      });
    }
    for (const [key, prompt] of entries(adapter.prompts)) {
      if (!prompt || !Array.isArray(prompt.template)) {
        continue;
      }
      const name = typeof prompt.name === "string" ? prompt.name : key;
      prompt.template.forEach((message, position) => {
        if (!message || typeof message !== "object"
          || !literalUriMayAsk(model, adapter, message.resource)) {
          return;
        }
        results.push({
          message: "MCP prompt '" + name + "' embeds resource '" + message.resource
            + "', which may ask for input (elicit), and the rounds of a prompts/get do not carry its questions. The adapter fails"
            + " to load: embed a resource that does not ask, or ask in a tool.",
          path: [...path, "prompts", key, "template", position, "resource"],
        });
      });
    }
  }
  return results;
}

/** Whether `uri` is a literal URI (no placeholder) of a resource that may ask. */
function literalUriMayAsk(model, adapter, uri) {
  return typeof uri === "string" && !uri.includes("{{") && !uri.startsWith(SKILL)
    && resourceMayAsk(model, adapter, uri);
}

/** Whether the resource of `adapter` that serves `uri`, picked as resources/read picks it, asks. */
function resourceMayAsk(model, adapter, uri) {
  for (const [, resource] of entries(adapter.resources)) {
    if (!resource || typeof resource !== "object") {
      continue;
    }
    if (resource.location !== undefined && resource.location !== null) {
      if (uri === resource.uri || uri.startsWith(resource.uri + "/")) {
        return false;
      }
    } else if (templateMatches(resource.uri, uri)) {
      return mayAsk(model, resource);
    }
  }
  return false;
}

/** `ResourceHandler.matchTemplate`: an exact URI, or a template whose {param} parts match. */
function templateMatches(specUri, uri) {
  if (typeof specUri !== "string") {
    return false;
  }
  if (!specUri.includes("{")) {
    return specUri === uri;
  }
  let pattern = "";
  let last = 0;
  for (const match of specUri.matchAll(TEMPLATE_VARIABLE)) {
    pattern += escapeRegExp(specUri.slice(last, match.index)) + "([^/]+)";
    last = match.index + match[0].length;
  }
  pattern += escapeRegExp(specUri.slice(last));
  // `pattern` is built from escapeRegExp output and `([^/]+)`, so it matches literally.
  // nosemgrep: javascript.lang.security.audit.detect-non-literal-regexp.detect-non-literal-regexp
  return new RegExp("^" + pattern + "$").test(uri);
}

/** Whether a unit (a resource or a flow) may ask: its singleton `call:` or one of its steps. */
function mayAsk(model, unit) {
  const target = unit.call && typeof unit.call === "object" ? unit.call.operation : unit.call;
  if (typeof target === "string" && model.asks.has(target)) {
    return true;
  }
  return stepsAsk(model, unit.steps);
}

/** Whether a step list, or one of the steps nested in it, asks or calls something that asks. */
function stepsAsk(model, steps) {
  return entries(steps).some(([, step]) => stepAsks(model, step));
}

function stepAsks(model, step) {
  if (!step || typeof step !== "object") {
    return false;
  }
  // Elicitation.modes: an elicit step asks for a form or a URL, sample for sampling, roots for roots
  if (step.type === "elicit" || step.type === "sample" || step.type === "roots") {
    return true;
  }
  if (step.type === "call" && typeof step.what === "string" && model.asks.has(step.what)) {
    return true;
  }
  // NestedSteps: a sequence's steps, a parallel's tracks, a choice's then and else, a forEach's do
  return stepsAsk(model, step.steps) || stepsAsk(model, step.tracks)
    || nestedAsks(model, step.then) || nestedAsks(model, step.else) || nestedAsks(model, step.do);
}

function nestedAsks(model, nested) {
  return Array.isArray(nested) ? stepsAsk(model, nested) : stepAsks(model, nested);
}

function buildModel(doc) {
  const capability = doc.capability && typeof doc.capability === "object" ? doc.capability : {};
  const sections = (name) => [
    { list: doc[name], base: [name] },
    { list: capability[name], base: ["capability", name] },
  ];

  const asks = new Set(); // "ns.tool" and "ns.flow" that may ask
  for (const { list } of sections("consumes")) {
    for (const [, consumed] of entries(list)) {
      if (!consumed || consumed.type !== "mcp" || typeof consumed.namespace !== "string"
        || typeof consumed.import === "string") {
        continue;
      }
      for (const [key, tool] of entries(consumed.tools)) {
        const name = tool && typeof tool.name === "string" ? tool.name : key;
        if (tool && (tool.mayElicit === true || tool.maySample === true
          || tool.mayListRoots === true)) {
          asks.add(consumed.namespace + "." + name);
        }
      }
    }
  }

  const flows = new Map(); // "ns.flow" -> flow
  for (const { list } of sections("aggregates")) {
    for (const [, aggregate] of entries(list)) {
      if (!aggregate || typeof aggregate.namespace !== "string") {
        continue;
      }
      for (const [key, flow] of entries(aggregate.flows)) {
        if (flow && typeof flow === "object") {
          const name = typeof flow.name === "string" ? flow.name : key;
          flows.set(aggregate.namespace + "." + name, flow);
        }
      }
    }
  }

  const model = { asks, adapters: [] };
  // Iterate to a fixed point: each pass adds a flow or stops, so a cycle of calls ends
  let added = true;
  while (added) {
    added = false;
    for (const [name, flow] of flows) {
      if (!asks.has(name) && mayAsk(model, flow)) {
        asks.add(name);
        added = true;
      }
    }
  }

  for (const { list, base } of sections("exposes")) {
    for (const [index, adapter] of entries(list)) {
      if (adapter && adapter.type === "mcp") {
        model.adapters.push({ adapter, path: [...base, index] });
      }
    }
  }
  return model;
}

function escapeRegExp(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function entries(collection) {
  if (Array.isArray(collection)) {
    return collection.map((value, i) => [i, value]);
  }
  if (collection && typeof collection === "object") {
    return Object.entries(collection);
  }
  return [];
}
