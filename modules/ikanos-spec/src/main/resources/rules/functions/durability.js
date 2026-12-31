/**
 * Polychro rule function: durability
 *
 * Checks the combination of a capability's durability mode (the control port's
 * `durability.mode`, `none` when absent) and the constructs that need one.
 * Select the check with `functionOptions.check`:
 *
 *   - "task-mode":      a flow declares `semantics.interaction.mode: task` while
 *                       the capability runs under `none`: there is nowhere to
 *                       keep the task;
 *   - "elicit-safety":  under `none`, an `elicit`, `sample` or `roots` step (a step
 *                       that asks the caller) follows a call step whose
 *                       target is not read-only. Without a journal, an answer
 *                       replays the steps from the start, so that call would run
 *                       again. A target is read-only when it is a consumed HTTP
 *                       operation with a safe method (RFC 9110), a consumed MCP
 *                       tool with `hints.readOnly: true`, or a flow declaring
 *                       `semantics.safe: true`. Targets in an imported namespace
 *                       are out of reach of a single-document lint and skipped;
 *   - "sealing-key-binds": `durability.sealingKey` is not a single Mustache
 *                       expression naming a key declared in `binds` or
 *                       `capability.binds` (`{{KEY}}` or `{{namespace.KEY}}`);
 *   - "store-password-binds": the same, for `durability.store.password`;
 *   - "distributed-sealing-key": the `distributed` mode declares no
 *                       `sealingKey`, so each replica would draw its own key and
 *                       could not open the state another replica sealed;
 *   - "local-sealing-key": the `local` mode declares no `sealingKey` while a
 *                       consumed MCP adapter or an `oauth2` authentication
 *                       (except with `propagation: exchange`) or an
 *                       exposed MCP tool or resource with `cache` keeps state
 *                       in the store, which a random key would
 *                       leave unreadable after a restart;
 *   - "mode-store-type": `durability.store.type` is declared and is not the
 *                       store of the mode (`memory` for `memory`, `h2` for
 *                       `local`, `postgres` for `distributed`);
 *   - "distributed-store": the `distributed` mode declares no `store`, or a
 *                       `store` without `url`.
 */

/** The step types that ask the caller and replay the steps before them under `none`. */
const ASKING_STEPS = new Set(["elicit", "sample", "roots"]);

const MODE_STORE = { memory: "memory", local: "h2", distributed: "postgres" };
const SAFE_METHODS = new Set(["GET", "HEAD", "OPTIONS"]);
const MUSTACHE_PATTERN = /^\{\{\s*(?:([A-Za-z0-9_-]+)\.)?([A-Za-z0-9_-]+)\s*\}\}$/;

export default function durability(targetVal, options) {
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

  const control = findControl(capability);
  const check = options && options.check;
  if (check === "task-mode") {
    return control.mode === "none" ? checkTaskMode(capability) : [];
  }
  if (check === "elicit-safety") {
    return control.mode === "none" ? checkElicitSafety(capability) : [];
  }
  if (check === "sealing-key-binds") {
    const durability = control.adapter && control.adapter.durability;
    return checkBinding(targetVal, durability && durability.sealingKey,
      control.path.concat("durability", "sealingKey"), "durability.sealingKey", "key",
      "IKANOS_SEALING_KEY");
  }
  if (check === "store-password-binds") {
    const durability = control.adapter && control.adapter.durability;
    const store = durability && durability.store;
    return checkBinding(targetVal, store && store.password,
      control.path.concat("durability", "store", "password"), "durability.store.password",
      "password", "DURABLE_DB_PASSWORD");
  }
  if (check === "distributed-sealing-key") {
    return checkDistributedSealingKey(control);
  }
  if (check === "local-sealing-key") {
    return checkLocalSealingKey(capability, control);
  }
  if (check === "mode-store-type") {
    return checkModeStoreType(control);
  }
  if (check === "distributed-store") {
    return checkDistributedStore(control);
  }
  return;
}

function checkModeStoreType(control) {
  const expected = MODE_STORE[control.mode];
  const store = control.adapter && control.adapter.durability && control.adapter.durability.store;
  const type = store && store.type;
  if (!expected || typeof type !== "string" || type === expected) {
    return [];
  }
  return [{
    message: "The " + control.mode + " durability mode keeps executions in a '" + expected
      + "' store; store type '" + type + "' cannot serve it.",
    path: control.path.concat("durability", "store", "type"),
  }];
}

function checkDistributedStore(control) {
  if (control.mode !== "distributed") {
    return [];
  }
  const durability = control.adapter.durability;
  const store = durability.store;
  if (!store || typeof store !== "object") {
    return [{
      message: "The distributed durability mode needs durability.store with a url: the JDBC "
        + "URL of the database its replicas share.",
      path: control.path.concat("durability"),
    }];
  }
  if (typeof store.url !== "string" || store.url.trim() === "") {
    return [{
      message: "The distributed durability mode needs durability.store.url: the JDBC URL of "
        + "the database its replicas share.",
      path: control.path.concat("durability", "store"),
    }];
  }
  return [];
}

function checkDistributedSealingKey(control) {
  if (control.mode !== "distributed") {
    return [];
  }
  const declared = control.adapter.durability.sealingKey;
  if (typeof declared === "string" && declared.trim() !== "") {
    return [];
  }
  return [{
    message: "The distributed durability mode needs durability.sealingKey: replicas must share "
      + "one key to open the state each other sealed.",
    path: control.path.concat("durability"),
  }];
}

function checkLocalSealingKey(capability, control) {
  if (control.mode !== "local") {
    return [];
  }
  const declared = control.adapter.durability.sealingKey;
  if (typeof declared === "string" && declared.trim() !== "") {
    return [];
  }
  const keeping = [];
  for (const c of entries(capability.consumes)) {
    const adapter = c.value;
    if (!adapter || typeof adapter !== "object" || typeof adapter.namespace !== "string") {
      continue;
    }
    const authentication = adapter.authentication;
    const oauth2 = authentication && typeof authentication === "object"
      && authentication.type === "oauth2";
    // Under propagation: exchange, what an adapter gets is its caller's, never stored.
    if (oauth2 ? authentication.propagation !== "exchange" : adapter.type === "mcp") {
      keeping.push("'" + adapter.namespace + "'");
    }
  }
  const caching = [];
  for (const e of entries(capability.exposes)) {
    const adapter = e.value;
    if (!adapter || typeof adapter !== "object" || adapter.type !== "mcp") {
      continue;
    }
    const declares = (block) => entries(block).some((item) => item.value
      && typeof item.value === "object" && item.value.cache !== undefined);
    if (declares(adapter.tools) || declares(adapter.resources)) {
      caching.push("'" + (adapter.namespace || adapter.port) + "'");
    }
  }
  if (keeping.length === 0 && caching.length === 0) {
    return [];
  }
  const who = [];
  if (keeping.length > 0) {
    who.push("consumes " + keeping.join(", "));
  }
  if (caching.length > 0) {
    who.push("exposes " + caching.join(", ") + " (cache)");
  }
  return [{
    message: "The local durability mode needs durability.sealingKey: " + who.join(" and ")
      + " keep their state in the store, sealed, and a random key "
      + "would leave it unreadable after a restart.",
    path: control.path.concat("durability"),
  }];
}

// Messages never quote the value: it may be a secret, and the linter could read double braces
// as a placeholder.
function checkBinding(doc, declared, path, field, noun, example) {
  if (typeof declared !== "string" || declared.trim() === "") {
    return [];
  }
  const match = declared.match(MUSTACHE_PATTERN);
  if (!match) {
    return [{
      message: field + " is written into the capability. Reference a binding "
        + "key instead, such as " + example + " in double braces, so the " + noun
        + " stays out of source control.",
      path,
    }];
  }
  const bindings = collectBindings(doc);
  const ns = match[1];
  const key = match[2];
  if (ns !== undefined) {
    const keys = bindings.byNamespace.get(ns);
    if (!keys) {
      return [{
        message: field + " references binding namespace '" + ns
          + "', but no matching entry exists in 'binds' or 'capability.binds'.",
        path,
      }];
    }
    if (!keys.has(key)) {
      return [{
        message: field + " references key '" + key + "' on binding '" + ns
          + "', but that key is not declared. Add it to the keys of the '" + ns
          + "' entry in capability.binds.",
        path,
      }];
    }
    return [];
  }
  if (!bindings.allKeys.has(key)) {
    return [{
      message: field + " references key '" + key + "', but no binding declares "
        + "it. Add it to the keys of an entry in 'capability.binds'.",
      path,
    }];
  }
  return [];
}

function collectBindings(doc) {
  const result = { byNamespace: new Map(), allKeys: new Set() };
  const all = [];
  if (Array.isArray(doc.binds)) {
    all.push(...doc.binds);
  }
  if (doc.capability && Array.isArray(doc.capability.binds)) {
    all.push(...doc.capability.binds);
  }
  for (const bind of all) {
    if (!bind || typeof bind !== "object" || typeof bind.namespace !== "string") {
      continue;
    }
    const keys = result.byNamespace.get(bind.namespace) || new Set();
    if (bind.keys && typeof bind.keys === "object") {
      for (const k of Object.keys(bind.keys)) {
        keys.add(k);
        result.allKeys.add(k);
      }
    }
    result.byNamespace.set(bind.namespace, keys);
  }
  return result;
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

/**
 * Every step of a step list, depth first: each step, then the tracks of a
 * `parallel` step, the steps of a `sequence`, the `do` of a `forEach` and the
 * paths of a `choice`, with locators relative to the list.
 */
function allSteps(collection) {
  const all = [];
  for (const s of entries(collection)) {
    all.push(s);
    const step = s.value;
    if (step && typeof step === "object") {
      for (const key of ["tracks", "steps"]) {
        if (Array.isArray(step[key])) {
          for (const inner of allSteps(step[key])) {
            all.push({ key: inner.key, value: inner.value, locator: s.locator.concat(key, ...inner.locator) });
          }
        }
      }
      for (const key of ["do", "then", "else"]) {
        if (step[key] && typeof step[key] === "object" && !Array.isArray(step[key])) {
          const body = Object.assign({ name: key }, step[key]);
          for (const inner of allSteps([body])) {
            all.push({ key: inner.key, value: inner.value,
              locator: s.locator.concat(key, ...inner.locator.slice(1)) });
          }
        }
      }
    }
  }
  return all;
}

function findControl(capability) {
  for (const e of entries(capability.exposes)) {
    const adapter = e.value;
    if (adapter && adapter.type === "control") {
      const declared = adapter.durability && typeof adapter.durability.mode === "string"
        ? adapter.durability.mode : "none";
      return { mode: declared, adapter, path: ["capability", "exposes", ...e.locator] };
    }
  }
  return { mode: "none", adapter: null, path: ["capability", "exposes"] };
}

function flowsOf(capability) {
  const flows = []; // { key, flow, path }
  for (const agg of entries(capability.aggregates)) {
    const aggregate = agg.value;
    if (!aggregate || typeof aggregate.namespace !== "string") {
      continue;
    }
    for (const f of entries(aggregate.flows)) {
      if (f.value && typeof f.value === "object") {
        flows.push({
          key: aggregate.namespace + "." + f.key,
          flow: f.value,
          path: ["capability", "aggregates", ...agg.locator, "flows", ...f.locator],
        });
      }
    }
  }
  return flows;
}

function checkTaskMode(capability) {
  const results = [];
  for (const { key, flow, path } of flowsOf(capability)) {
    const interaction = flow.semantics && flow.semantics.interaction;
    if (interaction && interaction.mode === "task") {
      results.push({
        message: "Flow '" + key + "' declares interaction mode 'task', but the capability "
          + "has no durability mode to keep tasks in. Declare `durability: { mode: memory }` "
          + "on the control port.",
        path: path.concat("semantics", "interaction", "mode"),
      });
    }
  }
  return results;
}

function buildSafety(capability) {
  const safe = new Map(); // "ns.name" -> true | false
  const imported = new Set();
  const asks = new Set(); // "ns.tool" of consumed MCP tools declared mayElicit: true
  for (const c of entries(capability.consumes)) {
    const consumed = c.value;
    if (consumed && typeof consumed.import === "string") {
      imported.add(typeof consumed.as === "string" ? consumed.as : consumed.import);
      continue;
    }
    if (!consumed || typeof consumed.namespace !== "string") {
      continue;
    }
    if (consumed.type === "mcp") {
      for (const t of entries(consumed.tools)) {
        const hints = t.value && t.value.hints;
        safe.set(consumed.namespace + "." + t.key, !!(hints && hints.readOnly === true));
        if (t.value && t.value.mayElicit === true) {
          asks.add(consumed.namespace + "." + t.key);
        }
      }
    } else if (consumed.type === "sql") {
      // A statement reads unless it declares readOnly: false; a stored procedure must declare it
      for (const p of entries(consumed.procedures)) {
        safe.set(consumed.namespace + "." + p.key, !(p.value && p.value.readOnly === false));
      }
    } else {
      for (const r of entries(consumed.resources)) {
        for (const o of entries(r.value && r.value.operations)) {
          const method = o.value && typeof o.value.method === "string"
            ? o.value.method.toUpperCase() : "";
          safe.set(consumed.namespace + "." + o.key, SAFE_METHODS.has(method));
        }
      }
    }
  }
  const flows = flowsOf(capability);
  for (const { key, flow } of flows) {
    safe.set(key, !!(flow.semantics && flow.semantics.safe === true));
  }
  // A flow that asks, or calls a tool or flow that does, at any depth, asks too. Iterate to a
  // fixed point: each pass adds at least one flow or stops, so a cycle of calls ends.
  let added = true;
  while (added) {
    added = false;
    for (const { key, flow } of flows) {
      if (!asks.has(key) && flowAsks(flow, asks)) {
        asks.add(key);
        added = true;
      }
    }
  }
  return { safe, imported, asks };
}

/** The target of a singleton `call:`, given as a string or as `{ operation }`. */
function callTarget(call) {
  if (typeof call === "string") {
    return call;
  }
  return call && typeof call.operation === "string" ? call.operation : null;
}

function flowAsks(flow, asks) {
  const target = callTarget(flow.call);
  if (target && asks.has(target)) {
    return true;
  }
  for (const s of allSteps(flow.steps)) {
    const step = s.value;
    if (step && (ASKING_STEPS.has(step.type)
        || (step.type === "call" && typeof step.what === "string" && asks.has(step.what)))) {
      return true;
    }
  }
  return false;
}

function stepContainers(capability) {
  const containers = flowsOf(capability).map(({ key, flow, path }) => ({
    label: "Flow '" + key + "'", steps: flow.steps, path: path.concat("steps"),
  }));
  for (const e of entries(capability.exposes)) {
    const adapter = e.value;
    const base = ["capability", "exposes", ...e.locator];
    if (!adapter) {
      continue;
    }
    if (adapter.type === "mcp") {
      for (const t of entries(adapter.tools)) {
        containers.push({ label: "Tool '" + t.key + "'", steps: t.value && t.value.steps,
          path: base.concat("tools", ...t.locator, "steps") });
      }
      for (const r of entries(adapter.resources)) {
        containers.push({ label: "Resource '" + r.key + "'", steps: r.value && r.value.steps,
          path: base.concat("resources", ...r.locator, "steps") });
      }
      for (const p of entries(adapter.prompts)) {
        containers.push({ label: "Prompt '" + p.key + "'", steps: p.value && p.value.steps,
          path: base.concat("prompts", ...p.locator, "steps") });
      }
    } else if (adapter.type === "rest") {
      for (const r of entries(adapter.resources)) {
        for (const o of entries(r.value && r.value.operations)) {
          containers.push({ label: "Operation '" + o.key + "'", steps: o.value && o.value.steps,
            path: base.concat("resources", ...r.locator, "operations", ...o.locator, "steps") });
        }
      }
    }
  }
  return containers;
}

function checkElicitSafety(capability) {
  const { safe, imported, asks } = buildSafety(capability);
  const results = [];
  for (const container of stepContainers(capability)) {
    let unsafeCall = null;
    for (const s of allSteps(container.steps)) {
      const step = s.value;
      if (!step || typeof step !== "object") {
        continue;
      }
      // A call to a consumed MCP tool or a flow that may ask is a question too: the questions
      // pass through, and the answer replays the steps before it.
      const asksHere = ASKING_STEPS.has(step.type)
        || (step.type === "call" && typeof step.what === "string" && asks.has(step.what));
      if (asksHere && unsafeCall) {
        results.push({
          message: container.label + " asks for input in step '" + s.key + "' after step '"
            + unsafeCall + "', which is not read-only. Without a journal the answer replays "
            + "the steps, so that call would run again. Declare a durability mode on the "
            + "control port, or move the question before it.",
          path: container.path.concat(...s.locator),
        });
      }
      if (step.type === "call" && typeof step.what === "string" && !unsafeCall) {
        const dot = step.what.indexOf(".");
        const namespace = dot > 0 ? step.what.substring(0, dot) : step.what;
        if (!imported.has(namespace) && safe.get(step.what) === false) {
          unsafeCall = s.key;
        }
      }
    }
  }
  return results;
}
