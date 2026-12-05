/**
 * Polychro rule function: elicit-request-keys
 *
 * An `elicit`, `sample` or `roots` step that declares a `requestKey` is asked, and answered,
 * under that key as written, whatever the steps that call its flow. The answers of a request
 * accumulate over its rounds, so two input requests one exposed entry can make under the same key
 * would answer each other. For each MCP tool and resource and each REST operation, reports every
 * `requestKey` the entry reaches more than once: two steps declaring it, directly or through the
 * flows it calls, or one step in a flow the entry reaches twice. An entry with `ref` runs that
 * flow only. Calls into an imported namespace are out of reach of a single-document lint and
 * skipped. Mirrors the engine's RequestKeyValidator.
 *
 * Options:
 *   check: "rest-mcp-only"  Instead, reports each REST operation that reaches a `sample` or
 *                           `roots` step, directly or through the flows it calls or references:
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
    } else if (adapter.type === "rest") {
      for (const r of entries(adapter.resources)) {
        for (const o of entries(r.value && r.value.operations)) {
          check("Operation '" + o.key + "'", o.value, true, flows,
            base.concat("resources", ...r.locator, "operations", ...o.locator), results,
            mcpOnly);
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
  const declared = new Map(); // requestKey -> [step paths]
  declared.mcpOnly = []; // the sample and roots steps reached, as "<type> <path>"
  if (mayRef && typeof entry.ref === "string") {
    collectFlow(entry.ref, "", flows, declared, 0);
  } else {
    collectCall(entry.call, "", flows, declared, 0);
    collectSteps(entry.steps, "", flows, declared, 0);
  }
  if (mcpOnly) {
    for (const step of declared.mcpOnly) {
      const [type, stepPath] = step.split(" ");
      results.push({
        message: label + " reaches the " + type + " step '" + stepPath + "', which only an MCP"
          + " client can answer: expose it through an MCP tool, or remove the step from what"
          + " the REST operation runs.",
        path,
      });
    }
    return;
  }
  for (const [key, paths] of declared) {
    if (paths.length > 1) {
      results.push({
        message: label + " can ask for input twice under the requestKey '" + key + "' ("
          + paths.join(", ") + "): the answer to one would answer the other. Give each "
          + "step that asks (elicit, sample or roots) a requestKey of its own, or call its"
          + " flow once.",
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

function collectFlow(name, prefix, flows, declared, depth) {
  const flow = flows.get(name);
  // A cycle is reported by ikanos-flow-call-no-cycle: stop instead of looping.
  if (!flow || depth > flows.size) {
    return;
  }
  collectCall(flow.call, prefix, flows, declared, depth + 1);
  collectSteps(flow.steps, prefix, flows, declared, depth + 1);
}

function collectCall(call, prefix, flows, declared, depth) {
  const target = callTarget(call);
  if (target) {
    collectFlow(target, prefix + "call/", flows, declared, depth);
  }
}

function collectSteps(steps, prefix, flows, declared, depth) {
  for (const s of entries(steps)) {
    const step = s.value;
    if (!step || typeof step !== "object") {
      continue;
    }
    const path = prefix + "steps/" + s.key;
    if (MCP_ONLY_STEPS.has(step.type)) {
      declared.mcpOnly.push(step.type + " " + path);
    }
    if (ASKING_STEPS.has(step.type) && typeof step.requestKey === "string") {
      if (!declared.has(step.requestKey)) {
        declared.set(step.requestKey, []);
      }
      declared.get(step.requestKey).push(path);
    } else if (step.type === "call" && typeof step.call === "string") {
      collectFlow(step.call, path + "/", flows, declared, depth);
    }
  }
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
