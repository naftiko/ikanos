/**
 * Polychro rule function: elicit-request-keys
 *
 * An `elicit`, `sample` or `roots` step that declares a `requestKey` is asked, and answered,
 * under that key as written, whatever the steps that call its flow. The answers of a request accumulate over its
 * rounds, so two input requests one exposed entry can make under the same key would answer each
 * other. For each MCP tool and resource and each REST operation, reports every `requestKey` the
 * entry reaches more than once: two steps declaring it, directly or through the flows it calls,
 * or one step in a flow the entry reaches twice. It walks into `sequence` steps, `choice` branches
 * (`then` and `else` are alternatives: one runs), `forEach` `do` and `parallel` tracks, and
 * reports a fixed `requestKey` reached inside a `forEach` or a `parallel` track, directly or
 * through a flow called there: every iteration, or every track, would ask under it in one round.
 * An entry with `ref` runs that flow only. Calls
 * into an imported namespace are out of reach of a single-document lint and skipped. Mirrors the
 * engine's RequestKeyValidator.
 *
 * Options:
 *   check: "rest-mcp-only"  Instead, reports each REST operation that reaches a `sample` or
 *                           `roots` step, or a consumed MCP tool with `maySample` or
 *                           `mayListRoots`, directly or through the flows it calls or references:
 *                           sampling and roots requests are MCP only, as the engine refuses at
 *                           load (McpOnlyStepValidator).
 */

/** The step types that ask the caller under their requestKey. */
const ASKING_STEPS = new Set(["elicit", "sample", "roots"]);
/** The step types that only an MCP client can answer. */
const MCP_ONLY_STEPS = new Set(["sample", "roots"]);

export default function elicitRequestKeys(targetVal, options) {
  const mcpOnly = !!(options && options.check === "rest-mcp-only");
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const capability =
    targetVal.capability && typeof targetVal.capability === "object"
      ? targetVal.capability
      : null;
  if (!capability) {
    return;
  }
  const flows = flowsOf(capability);
  flows.tools = consumedTools(capability);
  const results = [];
  for (const e of entries(capability.exposes)) {
    const adapter = e.value;
    const base = ["capability", "exposes", ...e.locator];
    if (!adapter) {
      continue;
    }
    if (adapter.type === "mcp" && !mcpOnly) {
      for (const t of entries(adapter.tools)) {
        check("Tool '" + t.key + "'", t.value, true, flows,
          base.concat("tools", ...t.locator), results);
      }
      for (const r of entries(adapter.resources)) {
        check("Resource '" + r.key + "'", r.value, false, flows,
          base.concat("resources", ...r.locator), results);
      }
      for (const p of entries(adapter.prompts)) {
        check("Prompt '" + p.key + "'", p.value, false, flows,
          base.concat("prompts", ...p.locator), results);
      }
    } else if (adapter.type === "rest") {
      for (const r of entries(adapter.resources)) {
        for (const o of entries(r.value && r.value.operations)) {
          check("Operation '" + o.key + "'", o.value, true, flows,
            base.concat("resources", ...r.locator, "operations", ...o.locator), results, mcpOnly);
        }
      }
    }
  }
  return results;
}

function check(label, entry, mayRef, flows, path, results, mcpOnly) {
  if (!entry || typeof entry !== "object") {
    return;
  }
  // requestKey -> [step paths]; mcpOnly describes the sample and roots steps reached, and the
  // consumed MCP tools that may sample or list roots
  const walk = { flows, declared: new Map(), repeated: new Map(), mcpOnly: [] };
  if (mayRef && typeof entry.ref === "string") {
    collectFlow(entry.ref, "", walk, null, 0);
  } else {
    collectCall(entry.call, "", walk, null, 0);
    collectSteps(entry.steps, "steps/", walk, null, 0);
  }
  if (mcpOnly) {
    for (const reached of walk.mcpOnly) {
      results.push({
        message: label + " reaches the " + reached + ", which only an MCP"
          + " client can answer: expose it through an MCP tool, or remove the "
          + (reached.startsWith("consumed MCP tool") ? "call" : "step") + " from what"
          + " the REST operation runs.",
        path,
      });
    }
    return;
  }
  for (const [key, paths] of walk.repeated) {
    results.push({
      message: label + " reaches the requestKey '" + key + "' inside a forEach or a parallel "
        + "track (" + paths.join(", ") + "): every iteration, or every track, would ask under "
        + "that key in one round, and one answer would fill them all. Remove the requestKey "
        + "there: the step then keeps its path key, which is unique for each iteration and "
        + "track.",
      path,
    });
  }
  for (const [key, paths] of walk.declared) {
    // A key reached inside a forEach or a track is already reported above.
    if (paths.length > 1 && !walk.repeated.has(key)) {
      results.push({
        message: label + " can ask for input twice under the requestKey '" + key + "' ("
          + paths.join(", ") + "): the answer to one would answer the other. Give each "
          + "step that asks (elicit, sample or roots) a requestKey of its own, or call its flow once.",
        path,
      });
    }
  }
}

/** The target of a singleton `call:`, given as a string or as `{ operation }`. */
function callTarget(call) {
  if (typeof call === "string") {
    return call;
  }
  return call && typeof call.operation === "string" ? call.operation : null;
}

/** `repeat` names the forEach or parallel step the walk is inside, or null. */
function collectFlow(name, prefix, walk, repeat, depth) {
  const tool = walk.flows.tools && walk.flows.tools.get(name);
  if (tool && (tool.maySample === true || tool.mayListRoots === true)) {
    walk.mcpOnly.push("consumed MCP tool '" + name + "' at '"
      + (prefix ? prefix.slice(0, -1) : "call") + "' (it declares "
      + (tool.maySample === true ? "maySample" : "mayListRoots") + ")");
  }
  const flow = walk.flows.get(name);
  // A cycle is reported by ikanos-flow-call-no-cycle: stop instead of looping.
  if (!flow || depth > walk.flows.size) {
    return;
  }
  collectCall(flow.call, prefix, walk, repeat, depth + 1);
  collectSteps(flow.steps, prefix + "steps/", walk, repeat, depth + 1);
}

function collectCall(call, prefix, walk, repeat, depth) {
  const target = callTarget(call);
  if (target) {
    collectFlow(target, prefix + "call/", walk, repeat, depth);
  }
}

/** Walks the steps in order. `base` is the path of the steps' parent, ending in "/". */
function collectSteps(steps, base, walk, repeat, depth) {
  for (const s of entries(steps)) {
    collectStep(s.key, s.value, base, walk, repeat, depth);
  }
}

function collectStep(key, step, base, walk, repeat, depth) {
  if (!step || typeof step !== "object") {
    return;
  }
  const path = base + key;
  if (MCP_ONLY_STEPS.has(step.type)) {
    walk.mcpOnly.push(step.type + " step '" + path + "'");
  }
  if (ASKING_STEPS.has(step.type) && typeof step.requestKey === "string") {
    declare(walk.declared, step.requestKey, path);
    if (repeat) {
      declare(walk.repeated, step.requestKey, path);
    }
  } else if (step.type === "call" && typeof step.what === "string") {
    collectFlow(step.what, path + "/", walk, repeat, depth);
  } else if (step.type === "sequence") {
    collectSteps(step.steps, path + "/", walk, repeat, depth);
  } else if (step.type === "choice") {
    collectChoice(step, path, walk, repeat, depth);
  } else if (step.type === "forEach") {
    collectStep("do", step.do, path + "/", walk, repeat || "forEach '" + key + "'", depth);
  } else if (step.type === "parallel") {
    collectSteps(step.tracks, path + "/", walk, repeat || "parallel '" + key + "'", depth);
  }
}

/**
 * The `then` and `else` steps are alternatives: one runs, so a key both declare counts once, and
 * a key reached twice in one of them still counts twice.
 */
function collectChoice(step, path, walk, repeat, depth) {
  const before = walk.declared;
  const thenKeys = new Map();
  const elseKeys = new Map();
  walk.declared = thenKeys;
  collectStep("then", step.then, path + "/", walk, repeat, depth);
  walk.declared = elseKeys;
  collectStep("else", step.else, path + "/", walk, repeat, depth);
  walk.declared = before;
  const merged = new Map(thenKeys);
  for (const [key, paths] of elseKeys) {
    if (!merged.has(key) || paths.length > merged.get(key).length) {
      merged.set(key, paths);
    }
  }
  for (const [key, paths] of merged) {
    for (const p of paths) {
      declare(before, key, p);
    }
  }
}

function declare(into, key, path) {
  if (!into.has(key)) {
    into.set(key, []);
  }
  into.get(key).push(path);
}

function entries(collection) {
  if (Array.isArray(collection)) {
    return collection.map((value, index) => ({
      key: value && typeof value.name === "string" ? value.name : String(index),
      value,
      locator: [index],
    }));
  }
  if (collection && typeof collection === "object") {
    return Object.keys(collection).map((key) => ({
      key,
      value: collection[key],
      locator: [key],
    }));
  }
  return [];
}

function flowsOf(capability) {
  const flows = new Map(); // "ns.name" -> flow
  for (const agg of entries(capability.aggregates)) {
    const aggregate = agg.value;
    if (!aggregate || typeof aggregate.namespace !== "string") {
      continue;
    }
    for (const f of entries(aggregate.flows)) {
      if (f.value && typeof f.value === "object") {
        flows.set(aggregate.namespace + "." + f.key, f.value);
      }
    }
  }
  return flows;
}

/** The consumed MCP tools, by "namespace.tool". */
function consumedTools(capability) {
  const tools = new Map();
  for (const c of entries(capability.consumes)) {
    const client = c.value;
    if (client && client.type === "mcp" && typeof client.namespace === "string") {
      for (const t of entries(client.tools)) {
        if (t.value && typeof t.value === "object") {
          tools.set(client.namespace + "." + t.key, t.value);
        }
      }
    }
  }
  return tools;
}
