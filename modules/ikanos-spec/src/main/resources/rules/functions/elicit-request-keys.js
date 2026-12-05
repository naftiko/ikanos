/**
 * Polychro rule function: elicit-request-keys
 *
 * An `elicit` step that declares a `requestKey` is asked, and answered, under that key as
 * written, whatever the steps that call its flow. The answers of a request accumulate over its
 * rounds, so two input requests one exposed entry can make under the same key would answer each
 * other. For each MCP tool and resource and each REST operation, reports every `requestKey` the
 * entry reaches more than once: two steps declaring it, directly or through the flows it calls,
 * or one step in a flow the entry reaches twice. An entry with `ref` runs that flow only. Calls
 * into an imported namespace are out of reach of a single-document lint and skipped. Mirrors the
 * engine's RequestKeyValidator.
 */
export default function elicitRequestKeys(targetVal) {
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
    if (adapter.type === "mcp") {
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
            base.concat("resources", ...r.locator, "operations", ...o.locator), results);
        }
      }
    }
  }
  return results;
}

function check(label, entry, mayRef, flows, path, results) {
  if (!entry || typeof entry !== "object") {
    return;
  }
  const declared = new Map(); // requestKey -> [step paths]
  if (mayRef && typeof entry.ref === "string") {
    collectFlow(entry.ref, "", flows, declared, 0);
  } else {
    collectCall(entry.call, "", flows, declared, 0);
    collectSteps(entry.steps, "", flows, declared, 0);
  }
  for (const [key, paths] of declared) {
    if (paths.length > 1) {
      results.push({
        message: label + " can ask for input twice under the requestKey '" + key + "' ("
          + paths.join(", ") + "): the answer to one would answer the other. Give each "
          + "elicit step a requestKey of its own, or call its flow once.",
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
    if (step.type === "elicit" && typeof step.requestKey === "string") {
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
