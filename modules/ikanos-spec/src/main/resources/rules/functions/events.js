/**
 * Polychro rule function: events
 *
 * Checks the MCP Events declarations of a capability (#1465) that the schema cannot express. Run on
 * the whole document (`given: "$"`), it builds each result path itself, like the other functions
 * here. Select the check with `functionOptions.check`:
 *
 *   - "root-name-reserved": an input, a `with` key or a step named after an event root that a
 *                       guard reads next to them. In a flow with an `await` step, `match` reads the
 *                       arriving event as `event`; in a direct route (an exposed MCP event with
 *                       `source`), the guards of the steps read the envelope as `data`, `eventId`,
 *                       `name` and `timestamp`. The engine refuses them when the capability loads
 *                       (`EventsValidator`);
 *   - "webhook-binds-reference": every variable of a webhook `publicUrl` and `verification.secrets`
 *                       is a key of `binds` or `capability.binds`, written bare (`{{KEY}}`) or with
 *                       its namespace (`{{namespace.KEY}}`). They render from the bindings alone,
 *                       once, when the capability loads, and the engine refuses another. Like the
 *                       engine, a variable inside a `{{#section}}` is not checked;
 *   - "webhook-secret-binds": a verification secret holds literal text, besides its Mustache tags:
 *                       the secret is written into the capability rather than read from a binding;
 *   - "durable-ingress": a webhook source under durability mode `none`, where an acknowledged
 *                       event is held in memory only, and lost if the process stops first;
 *   - "webhook-event-match": a `webhooks` block that feeds several sources, one of which declares
 *                       no `delivery.match`, so it takes every delivery;
 *   - "webhooks-path-unique": a `webhooks` path that another `webhooks` block or an exposed adapter
 *                       on the same port also serves, or that holds the other's path;
 *   - "webhook-verification-timestamp": a verification with no signed time (`github`, or `custom`
 *                       without `timestamp`), whose replay protection rests on the event ID;
 *   - "event-has-producer": an aggregate contract no `emit` step publishes;
 *   - "event-no-cycles": flows chained through `on` and `emit` that start one another forever;
 *   - "event-past-tense-name": a contract whose name does not end in a past participle;
 *   - "event-kind-trigger": a `projection` contract published by no window trigger, or a
 *                       `derived` one published by no correlating flow or `await`.
 *   - "event-ordered-source": a trigger with `on.ordered` on an event that carries no ordering
 *                       key (`key`: a consumed source without `key`) or no partition
 *                       (`partition`: a source that is not a Kafka one), or on a contract.
 *   - "event-ordered-redundant": a trigger with `on.ordered` and `correlate` or `window`, which
 *                       start one execution per key or window already.
 *   - "await-key-match": an `await` step whose `match` has no top-level `==` between a field of
 *                       `event` and a value known when the step starts, through which the
 *                       engine finds the waits an arriving event ends.
 *   - "await-durability": a flow with an `await` step under durability mode `none`, which keeps
 *                       no wait; with `functionOptions.mode: memory`, one under `memory`, whose
 *                       waits a restart loses.
 *   - "event-stateful-durability": a stateful trigger (`correlate`, `window`, `debounce`,
 *                       `throttle`) under durability mode `none`, which keeps no state; with
 *                       `functionOptions.mode: memory`, one under `memory`, whose state a
 *                       restart loses.
 *   - "schedule-one-form": a schedule (`on.schedule`) with both `cron` and `everyMs` or neither,
 *                       or declared beside `event` or `events`.
 *   - "schedule-cron-valid": a `cron` that is not five fields the engine reads, or a `timezone`
 *                       that is not an IANA zone.
 *   - "schedule-min-period": an `everyMs` under a minute.
 *   - "schedule-inputs-bound": a required input of a scheduled flow that `on.with` does not bind
 *                       and that has no default, so the schedule could never start the flow.
 *   - "schedule-no-stateful-options": a schedule beside `correlate`, `window`, `debounce` or
 *                       `throttle` or one of their fields (`complete`, `withinMs`, `onTimeout`,
 *                       `groupBy`, `maxEvents`, `onOverflow`), or beside `keyTtlMs` or `ordered`,
 *                       which only events read.
 *   - "schedule-needs-durability": a schedule under durability mode `none` or `memory`, where
 *                       each replica fires and a restart forgets the missed times.
 *   - "schedule-replay-idempotent": a schedule with `catchUp: all` or `overlap: allow` whose
 *                       flow calls an operation that is neither safe nor idempotent.
 *   - "schedule-has-effect": a scheduled flow with no `emit` step and only safe calls, whose
 *                       runs leave nothing behind.
 *
 * Messages never quote a secret's value.
 */
/** A Mustache tag: `{{{name}}}`, or `{{name}}` with an optional sigil (`#`, `^`, `/`, `&`, ...). */
const TAG = /\{\{\{\s*([^}]*?)\s*\}\}\}|\{\{\s*([#^\/!>&=]?)\s*([^}]*?)\s*\}\}/g;
/** The root `await.match` reads next to the inputs and steps of its flow. */
const AWAIT_ROOTS = ["event"];
/** The roots the step guards of a direct route read next to its step names. */
const DIRECT_ROUTE_ROOTS = ["data", "eventId", "name", "timestamp"];

function isObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

export default function events(document, options) {
  if (!isObject(document)) {
    return;
  }
  const check = options && options.check;
  const results = [];
  if (check === "root-name-reserved") {
    flows(document, (flow, path) => checkFlow(flow, path, results));
    exposedEvents(document, (event, path) => checkDirectRoute(event, path, results));
  } else if (check === "webhook-binds-reference") {
    const bindings = collectBindings(document);
    webhooks(document, (hooks, path) => {
      checkReferences(hooks.publicUrl, bindings, path.concat("publicUrl"), "publicUrl", results);
      secrets(hooks).forEach((secret, index) => checkReferences(secret, bindings,
        path.concat("verification", "secrets", index), "secret " + (index + 1), results));
    });
  } else if (check === "durable-ingress") {
    checkDurableIngress(document, results);
  } else if (check === "webhook-event-match") {
    checkWebhookEventMatch(document, results);
  } else if (check === "webhooks-path-unique") {
    checkWebhooksPathUnique(document, results);
  } else if (check === "webhook-verification-timestamp") {
    webhooks(document, (hooks, path) => checkVerificationTimestamp(hooks, path, results));
  } else if (check === "event-has-producer") {
    checkHasProducer(document, results);
  } else if (check === "event-no-cycles") {
    checkNoCycles(document, results);
  } else if (check === "event-past-tense-name") {
    contracts(document, (name, contract, path) => checkPastTense(name, path, results));
  } else if (check === "event-kind-trigger") {
    checkKindTrigger(document, results);
  } else if (check === "event-ordered-source") {
    checkOrderedSource(document, results);
  } else if (check === "event-ordered-redundant") {
    checkOrderedRedundant(document, results);
  } else if (check === "event-stateful-durability") {
    checkStatefulDurability(document, options.mode === "memory" ? "memory" : "none", results);
  } else if (check === "await-key-match") {
    checkAwaitKeyMatch(document, results);
  } else if (check === "await-durability") {
    checkAwaitDurability(document, options.mode === "memory" ? "memory" : "none", results);
  } else if (typeof check === "string" && check.startsWith("schedule-")) {
    checkSchedules(document, check, results);
  } else if (typeof check === "string" && check.startsWith("schedulable-")) {
    checkSchedulable(document, check, results);
  } else if (check === "webhook-secret-binds") {
    webhooks(document, (hooks, path) => secrets(hooks).forEach((secret, index) => {
      if (typeof secret === "string" && secret.replace(TAG, "").trim() !== "") {
        results.push({
          message: "Webhook verification secret " + (index + 1) + " is written into the "
            + "capability. Reference a binding key instead, in double braces, so it stays out of "
            + "source control.",
          path: path.concat("verification", "secrets", index),
        });
      }
    }));
  }
  return results;
}

// ---------------------------------------------------------------------------------------------
// Where the declarations are
// ---------------------------------------------------------------------------------------------

function flows(document, visit) {
  const scan = (aggregates, basePath) => {
    if (!Array.isArray(aggregates)) {
      return;
    }
    aggregates.forEach((aggregate, index) => {
      if (!isObject(aggregate) || !isObject(aggregate.flows)) {
        return;
      }
      Object.entries(aggregate.flows).forEach(([name, flow]) => {
        if (isObject(flow)) {
          visit(flow, basePath.concat(index, "flows", name));
        }
      });
    });
  };
  scan(document.aggregates, ["aggregates"]);
  scan(document.capability && document.capability.aggregates, ["capability", "aggregates"]);
}

function exposedEvents(document, visit) {
  const scan = (exposes, basePath) => {
    if (!Array.isArray(exposes)) {
      return;
    }
    exposes.forEach((adapter, index) => {
      if (!isObject(adapter) || adapter.type !== "mcp" || !isObject(adapter.events)) {
        return;
      }
      Object.entries(adapter.events).forEach(([name, event]) => {
        if (isObject(event)) {
          visit(event, basePath.concat(index, "events", name));
        }
      });
    });
  };
  scan(document.exposes, ["exposes"]);
  scan(document.capability && document.capability.exposes, ["capability", "exposes"]);
}

function webhooks(document, visit) {
  const scan = (consumes, basePath) => {
    if (!Array.isArray(consumes)) {
      return;
    }
    consumes.forEach((adapter, index) => {
      if (isObject(adapter) && isObject(adapter.webhooks)) {
        visit(adapter.webhooks, basePath.concat(index, "webhooks"));
      }
    });
  };
  scan(document.consumes, ["consumes"]);
  scan(document.capability && document.capability.consumes, ["capability", "consumes"]);
}

function secrets(hooks) {
  const verification = hooks.verification;
  return isObject(verification) && Array.isArray(verification.secrets)
    ? verification.secrets : [];
}

// ---------------------------------------------------------------------------------------------
// root-name-reserved
// ---------------------------------------------------------------------------------------------

/** Every step of a list, nested ones included, with its path. */
function allSteps(steps, path, found) {
  if (!Array.isArray(steps)) {
    return found;
  }
  steps.forEach((step, index) => nested(step, path.concat(index), found));
  return found;
}

function nested(step, path, found) {
  if (!isObject(step)) {
    return;
  }
  found.push({ step, path });
  if (step.type === "sequence") {
    allSteps(step.steps, path.concat("steps"), found);
  }
  if (step.type === "parallel") {
    allSteps(step.tracks, path.concat("tracks"), found);
  }
  if (step.type === "forEach") {
    nested(step.do, path.concat("do"), found);
  }
  if (step.type === "choice") {
    nested(step.then, path.concat("then"), found);
    nested(step.else, path.concat("else"), found);
  }
}

/** A guard reads a name with `-` as `_`: `event` is also taken by a step of that snake name. */
function takes(roots, name) {
  return typeof name === "string" && (roots.includes(name) || roots.includes(name.replace(/-/g, "_")));
}

function checkFlow(flow, path, results) {
  const steps = allSteps(flow.steps, path.concat("steps"), []);
  if (!steps.some(({ step }) => step.type === "await")) {
    return;
  }
  const why = "the await steps of the flow read the arriving event under that name";
  const inputs = flow.inputParameters;
  if (isObject(inputs)) {
    Object.keys(inputs).filter((name) => takes(AWAIT_ROOTS, name)).forEach((name) => {
      results.push({
        message: "Input '" + name + "' is named after a reserved name: " + why + ". Rename it.",
        path: path.concat("inputParameters", name),
      });
    });
  }
  if (isObject(flow.with)) {
    Object.keys(flow.with).filter((name) => takes(AWAIT_ROOTS, name)).forEach((name) => {
      results.push({
        message: "The 'with' key '" + name + "' is named after a reserved name: " + why
          + ". Rename it.",
        path: path.concat("with", name),
      });
    });
  }
  reservedSteps(steps, AWAIT_ROOTS, why, results);
}

function checkDirectRoute(event, path, results) {
  reservedSteps(allSteps(event.steps, path.concat("steps"), []), DIRECT_ROUTE_ROOTS,
    "the guards of a direct route's steps read the event's envelope under that name", results);
}

function reservedSteps(steps, roots, why, results) {
  steps.filter(({ step }) => takes(roots, step.name)).forEach(({ step, path }) => {
    results.push({
      message: "Step '" + step.name + "' is named after a reserved name: " + why + ". Rename it.",
      path: path.concat("name"),
    });
  });
}

// ---------------------------------------------------------------------------------------------
// webhook-binds-reference
// ---------------------------------------------------------------------------------------------

function checkReferences(declared, bindings, path, field, results) {
  if (typeof declared !== "string") {
    return;
  }
  for (const reference of topLevelVariables(declared)) {
    if (!isBound(reference, bindings)) {
      results.push({
        message: "Webhook " + field + " uses the variable '" + reference + "', which no key of "
          + "'binds' or 'capability.binds' gives: it renders from the bindings alone, when the "
          + "capability loads.",
        path,
      });
    }
  }
}

/**
 * The variables of a template outside any section, in order and without repeats, as the engine
 * lists them: `{{name}}`, `{{{name}}}` and `{{&name}}`, not `.`.
 */
function topLevelVariables(template) {
  const found = [];
  let depth = 0;
  for (const match of template.matchAll(TAG)) {
    const sigil = match[1] !== undefined ? "{" : match[2];
    const name = match[1] !== undefined ? match[1] : match[3];
    if (sigil === "#" || sigil === "^") {
      depth++;
    } else if (sigil === "/") {
      depth = Math.max(0, depth - 1);
    } else if ((sigil === "" || sigil === "&" || sigil === "{") && depth === 0
        && name !== "" && name !== "." && !found.includes(name)) {
      found.push(name);
    }
  }
  return found;
}

function isBound(reference, bindings) {
  const dot = reference.indexOf(".");
  if (dot < 0) {
    return bindings.allKeys.has(reference);
  }
  const keys = bindings.byNamespace.get(reference.substring(0, dot));
  return keys !== undefined && keys.has(reference.substring(dot + 1));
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

// ---------------------------------------------------------------------------------------------
// Phase 1 rules (#1474): sources, contracts and the flows between them
// ---------------------------------------------------------------------------------------------

/** The entries of a list or a map, each with the key or index that locates it. */
function entries(value) {
  if (Array.isArray(value)) {
    return value.map((item, index) => ({ key: index, value: item }));
  }
  return isObject(value) ? Object.entries(value).map(([key, item]) => ({ key, value: item })) : [];
}

/** Each consumed adapter, with its path. */
function consumed(document, visit) {
  const scan = (consumes, basePath) => entries(consumes).forEach(({ key, value }) => {
    if (isObject(value)) {
      visit(value, basePath.concat(key));
    }
  });
  scan(document.consumes, ["consumes"]);
  scan(document.capability && document.capability.consumes, ["capability", "consumes"]);
}

/** Each aggregate with a namespace, with its path. */
function aggregates(document, visit) {
  const scan = (list, basePath) => entries(list).forEach(({ key, value }) => {
    if (isObject(value) && typeof value.namespace === "string") {
      visit(value, basePath.concat(key));
    }
  });
  scan(document.aggregates, ["aggregates"]);
  scan(document.capability && document.capability.aggregates, ["capability", "aggregates"]);
}

/** Each aggregate contract, as `namespace.key`, with its path. */
function contracts(document, visit) {
  aggregates(document, (aggregate, path) => entries(aggregate.events).forEach(({ key, value }) => {
    if (isObject(value)) {
      visit(aggregate.namespace + "." + key, value, path.concat("events", key));
    }
  }));
}

/** Each flow, as `namespace.key`, with its path. */
function namedFlows(document, visit) {
  aggregates(document, (aggregate, path) => entries(aggregate.flows).forEach(({ key, value }) => {
    if (isObject(value)) {
      visit(aggregate.namespace + "." + key, value, path.concat("flows", key));
    }
  }));
}

/** The events a trigger starts its flow on. */
function triggerEvents(on) {
  if (!isObject(on)) {
    return [];
  }
  const names = [];
  if (typeof on.event === "string") {
    names.push(on.event);
  }
  if (Array.isArray(on.events)) {
    on.events.filter((name) => typeof name === "string").forEach((name) => names.push(name));
  }
  return names;
}

/** The contracts the emit steps of a flow publish, nested ones included. */
function emitted(flow, path) {
  return allSteps(flow.steps, path.concat("steps"), [])
    .filter(({ step }) => step.type === "emit" && typeof step.event === "string")
    .map(({ step }) => step.event);
}

function controlMode(document) {
  const scan = (exposes) => entries(exposes).map(({ value }) => value)
    .find((adapter) => isObject(adapter) && adapter.type === "control");
  const control = scan(document.exposes) || scan(document.capability && document.capability.exposes);
  return control && isObject(control.durability) && typeof control.durability.mode === "string"
    ? control.durability.mode : "none";
}

function webhookSources(adapter) {
  return entries(adapter.events).filter(({ value }) => isObject(value)
    && isObject(value.delivery) && value.delivery.type === "webhook");
}

function checkDurableIngress(document, results) {
  const mode = controlMode(document);
  if (mode === "local" || mode === "distributed") {
    return;
  }
  consumed(document, (adapter, path) => webhookSources(adapter).forEach(({ key }) => {
    results.push({
      message: "Event source '" + adapter.namespace + "." + key + "' receives webhooks under "
        + "durability mode '" + mode + "': a delivery is acknowledged before anything is kept "
        + "past a restart, and its event is lost if the process stops first. Declare 'local' "
        + "or 'distributed'.",
      path: path.concat("events", key),
    });
  }));
}

function checkWebhookEventMatch(document, results) {
  consumed(document, (adapter, path) => {
    const sources = webhookSources(adapter);
    if (sources.length < 2) {
      return;
    }
    sources.filter(({ value }) => typeof value.delivery.match !== "string")
      .forEach(({ key }) => {
        results.push({
          message: "Event source '" + adapter.namespace + "." + key + "' declares no "
            + "delivery.match, but its webhooks feed " + sources.length + " sources: it takes "
            + "every delivery. Tell its deliveries apart with a match.",
          path: path.concat("events", key, "delivery"),
        });
      });
  });
}

/** A path as a listener mounts it: the root is "". */
function mountPath(path) {
  return typeof path !== "string" || path === "/" ? "" : path.replace(/\/+$/, "");
}

function overlaps(a, b) {
  return a === b || (a !== "" && b.startsWith(a + "/")) || (b !== "" && a.startsWith(b + "/"));
}

function checkWebhooksPathUnique(document, results) {
  const mounts = []; // { port, path, what, hookPath, exclusive }
  const scanExposes = (exposes) => entries(exposes).forEach(({ value }) => {
    if (isObject(value) && Number.isInteger(value.port) && value.port > 0) {
      mounts.push({ port: value.port, path: mountPath(value.path),
        what: "the " + value.type + " adapter" + (value.namespace ? " '" + value.namespace + "'" : ""),
        // The control adapter shares its port with nothing, whatever the paths
        exclusive: value.type === "control" });
    }
  });
  scanExposes(document.exposes);
  scanExposes(document.capability && document.capability.exposes);
  webhooks(document, (hooks, path) => {
    if (!Number.isInteger(hooks.port)) {
      return;
    }
    const own = { port: hooks.port, path: mountPath(hooks.path), hookPath: path.concat("path"),
      what: "another webhooks block" };
    mounts.filter((other) => other.port === own.port
        && (other.exclusive || overlaps(own.path, other.path)))
      .forEach((other) => {
        results.push({
          message: other.exclusive
            ? "The webhooks on port " + own.port + " share it with " + other.what + ", which "
              + "needs a port of its own. Move the webhooks to another port."
            : "The webhooks path '" + (hooks.path || "/") + "' on port " + own.port
              + " overlaps " + other.what + " on that port, at '" + (other.path || "/") + "'. "
              + "Give each a distinct path, neither inside the other.",
          path: other.exclusive ? path.concat("port") : own.hookPath,
        });
      });
    mounts.push(own);
  });
}

function checkVerificationTimestamp(hooks, path, results) {
  const verification = isObject(hooks.verification) ? hooks.verification : {};
  const preset = typeof verification.preset === "string" ? verification.preset
    : "standard-webhooks";
  const unsigned = preset === "github"
    || (preset === "custom" && typeof verification.timestamp !== "string");
  if (unsigned) {
    results.push({
      message: "The webhook verification ('" + preset + "') signs no time, so a replayed "
        + "delivery passes it: replay protection rests on deduplication by event ID alone"
        + (preset === "custom" ? ". Declare 'timestamp' when the upstream signs one." : "."),
      path: path.concat("verification"),
    });
  }
}

function checkHasProducer(document, results) {
  const produced = new Set();
  namedFlows(document, (name, flow, path) => emitted(flow, path).forEach((e) => produced.add(e)));
  contracts(document, (name, contract, path) => {
    if (!produced.has(name)) {
      results.push({
        message: "Event contract '" + name + "' is emitted by no flow: no event of it is ever "
          + "published. Emit it from a flow, or remove it.",
        path,
      });
    }
  });
}

function checkNoCycles(document, results) {
  const flows = new Map(); // name -> { emits, path }
  const startedBy = new Map(); // event -> [flow]
  namedFlows(document, (name, flow, path) => {
    flows.set(name, { emits: emitted(flow, path), path });
    // A guarded trigger (on.when) starts only on some events, so it can end the chain
    if (isObject(flow.on) && typeof flow.on.when === "string") {
      return;
    }
    triggerEvents(flow.on).forEach((event) => {
      if (!startedBy.has(event)) {
        startedBy.set(event, []);
      }
      startedBy.get(event).push(name);
    });
  });
  const next = (name) => flows.get(name).emits.flatMap((event) => startedBy.get(event) || []);
  const reported = new Set();
  const state = new Map(); // name -> 1 visiting, 2 done
  const visit = (name, trail) => {
    state.set(name, 1);
    for (const following of next(name)) {
      if (state.get(following) === 1) {
        const cycle = trail.slice(trail.indexOf(following)).concat(following);
        const key = [...cycle.slice(0, -1)].sort().join(",");
        if (!reported.has(key)) {
          reported.add(key);
          results.push({
            message: "Flows start one another forever through on and emit: "
              + cycle.join(" -> ") + ". Break the chain with a guard (on.when) or another event.",
            path: flows.get(following).path.concat("on"),
          });
        }
      } else if (!state.has(following)) {
        visit(following, trail.concat(following));
      }
    }
    state.set(name, 2);
  };
  for (const name of flows.keys()) {
    if (!state.has(name)) {
      visit(name, [name]);
    }
  }
}

/** Past participles that do not end in -ed. */
const IRREGULAR = new Set(["begun", "bound", "bought", "broken", "brought", "built", "cast",
  "caught", "chosen", "come", "cut", "dealt", "done", "drawn", "driven", "eaten", "fallen",
  "felt", "forgotten", "found", "frozen", "given", "gone", "got", "gotten", "grown", "heard",
  "held", "hidden", "hit", "hurt", "kept", "known", "laid", "led", "left", "lent", "let", "lit",
  "lost", "made", "meant", "met", "paid", "put", "quit", "read", "rebuilt", "reset", "risen",
  "run", "said", "seen", "sent", "set", "shot", "shown", "shut", "sold", "sought", "spent",
  "split", "spoken", "stolen", "stood", "struck", "swept", "taken", "taught", "thought",
  "thrown", "told", "torn", "understood", "undone", "upset", "withdrawn", "woken", "won",
  "worn", "written"]);

function checkPastTense(name, path, results) {
  const words = name.substring(name.indexOf(".") + 1).split(/[-_]/).filter((w) => w !== "");
  const last = words.length === 0 ? "" : words[words.length - 1].toLowerCase();
  if (!last.endsWith("ed") && !IRREGULAR.has(last)) {
    results.push({
      message: "Event contract '" + name + "' should be named as a fact that happened, ending in "
        + "a past participle, such as 'ship-departed' or 'invoice-paid'.",
      path,
    });
  }
}

function checkKindTrigger(document, results) {
  const producers = new Map(); // contract -> [flow]
  namedFlows(document, (name, flow, path) => emitted(flow, path).forEach((event) => {
    if (!producers.has(event)) {
      producers.set(event, []);
    }
    producers.get(event).push({ flow, path });
  }));
  contracts(document, (name, contract, path) => {
    const flows = producers.get(name) || [];
    if (contract.kind === "derived" && !flows.some(({ flow, path: flowPath }) =>
        (isObject(flow.on) && typeof flow.on.correlate === "string")
        || allSteps(flow.steps, flowPath.concat("steps"), []).some(({ step }) => step.type === "await"))) {
      results.push({
        message: "Event contract '" + name + "' is derived, but no correlating flow (on.correlate) "
          + "and no flow that awaits another event (an await step) emits it: a derived event "
          + "follows from several.",
        path: path.concat("kind"),
      });
    }
    if (contract.kind === "projection" && !flows.some(({ flow }) =>
        isObject(flow.on) && isObject(flow.on.window))) {
      results.push({
        message: "Event contract '" + name + "' is a projection, but no flow with a window "
          + "trigger (on.window) emits it: a projection summarizes the events of a window.",
        path: path.concat("kind"),
      });
    }
  });
}

/** The stateful options a trigger declares: `correlate`, `window`, `debounce`, `throttle`. */
function statefulOptions(on) {
  if (!isObject(on)) {
    return [];
  }
  return ["correlate", "window", "debounce", "throttle"].filter((option) => on[option] !== undefined);
}

function checkStatefulDurability(document, flagged, results) {
  const mode = controlMode(document);
  if (mode !== flagged) {
    return;
  }
  namedFlows(document, (flowName, flow, path) => {
    const options = statefulOptions(flow.on);
    if (options.length === 0) {
      return;
    }
    results.push({
      message: mode === "none"
        ? "The trigger of flow '" + flowName + "' keeps state (" + options[0] + "), which "
          + "durability mode 'none' has no store for: the engine refuses it. Declare 'local', or "
          + "'memory' to keep it in process memory."
        : "The trigger of flow '" + flowName + "' keeps state (" + options[0] + ") under "
          + "durability mode 'memory': a restart loses the events it holds. Declare 'local' or "
          + "'distributed' to keep them.",
      path: path.concat("on", options[0]),
    });
  });
}

/** The `await` steps of a flow, nested ones included, with their paths. */
function awaitSteps(flow, path) {
  return allSteps(flow.steps, path.concat("steps"), [])
    .filter(({ step }) => step.type === "await");
}

/** `text` split at each top-level `operator`, or `[text]` when it has a top-level `||` or `?`. */
function splitTopLevel(text, operator) {
  const parts = [];
  let depth = 0;
  let quote = null;
  let from = 0;
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    if (quote !== null) {
      if (c === "\\") {
        i++;
      } else if (c === quote) {
        quote = null;
      }
      continue;
    }
    if (c === "'" || c === '"') {
      quote = c;
    } else if (c === "(" || c === "[" || c === "{") {
      depth++;
    } else if (c === ")" || c === "]" || c === "}") {
      depth--;
    } else if (depth === 0 && (text.startsWith("||", i) || c === "?")) {
      return [text];
    } else if (depth === 0 && text.startsWith(operator, i)) {
      const before = i > 0 ? text[i - 1] : " ";
      const after = i + operator.length < text.length ? text[i + operator.length] : " ";
      if (operator !== "==" || ("=!<>".indexOf(before) < 0 && after !== "=")) {
        parts.push(text.substring(from, i));
        i += operator.length - 1;
        from = i + 1;
      }
    }
  }
  parts.push(text.substring(from));
  return parts;
}

/** The root names an expression reads: identifiers neither after a `.` nor called, out of quotes. */
function rootNames(text) {
  const unquoted = text.replace(/'(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*"/g, "''");
  const names = new Set();
  const identifier = /(^|[^.\w])([A-Za-z_][\w]*)\s*(\()?/g;
  let found;
  while ((found = identifier.exec(unquoted)) !== null) {
    if (found[3] === undefined && !["true", "false", "null", "in"].includes(found[2])) {
      names.add(found[2]);
    }
  }
  return names;
}

function unwrapParentheses(text) {
  let stripped = text.trim();
  while (stripped.startsWith("(") && stripped.endsWith(")")
      && balanced(stripped.substring(1, stripped.length - 1))) {
    stripped = stripped.substring(1, stripped.length - 1).trim();
  }
  return stripped;
}

function balanced(text) {
  let depth = 0;
  for (const c of text) {
    depth += c === "(" ? 1 : c === ")" ? -1 : 0;
    if (depth < 0) {
      return false;
    }
  }
  return depth === 0;
}

/** Whether `match` has a top-level `==` between the event and a value known at the start. */
function hasIndexedEquality(match) {
  return splitTopLevel(unwrapParentheses(match), "&&").some((conjunct) => {
    const sides = splitTopLevel(unwrapParentheses(conjunct), "==");
    if (sides.length !== 2) {
      return false;
    }
    const left = rootNames(sides[0]);
    const right = rootNames(sides[1]);
    const eventOnly = (names) => names.size === 1 && names.has("event");
    const noEvent = (names, side) => !names.has("event") && side.trim() !== "";
    return (eventOnly(left) && noEvent(right, sides[1]))
      || (eventOnly(right) && noEvent(left, sides[0]));
  });
}

function checkAwaitKeyMatch(document, results) {
  namedFlows(document, (flowName, flow, path) => {
    awaitSteps(flow, path).forEach(({ step, path: stepPath }) => {
      if (typeof step.match === "string" && !hasIndexedEquality(step.match)) {
        results.push({
          message: "The match of await step '" + step.name + "' of flow '" + flowName + "' has "
            + "no top-level == between a field of the event and a value known when the step "
            + "starts, such as event.data.imo == imo: the engine finds the waits an arriving "
            + "event ends through it, and refuses the capability.",
          path: stepPath.concat("match"),
        });
      }
    });
  });
}

function checkAwaitDurability(document, flagged, results) {
  const mode = controlMode(document);
  if (mode !== flagged) {
    return;
  }
  namedFlows(document, (flowName, flow, path) => {
    awaitSteps(flow, path).forEach(({ step, path: stepPath }) => {
      results.push({
        message: mode === "none"
          ? "Await step '" + step.name + "' of flow '" + flowName + "' waits for an event, "
            + "which durability mode 'none' has no store for: the engine refuses it. Declare "
            + "'local', or 'memory' to keep the wait in process memory."
          : "Await step '" + step.name + "' of flow '" + flowName + "' waits under durability "
            + "mode 'memory': a restart loses the wait, and the flow never goes on. Declare "
            + "'local' or 'distributed' to keep it.",
        path: stepPath,
      });
    });
  });
}

function checkOrderedRedundant(document, results) {
  namedFlows(document, (flowName, flow, path) => {
    const on = flow.on;
    if (!isObject(on) || typeof on.ordered !== "string") {
      return;
    }
    const option = ["correlate", "window"].find((name) => on[name] !== undefined);
    if (option !== undefined) {
      results.push({
        message: "The trigger of flow '" + flowName + "' is ordered and declares " + option
          + ", which starts one execution per " + (option === "window" ? "window" : "correlation")
          + " already: ordering its starts by the last event's " + on.ordered
          + " rarely matters. Remove ordered.",
        path: path.concat("on", "ordered"),
      });
    }
  });
}

/**
 * The consumed sources, by `namespace.key`. Those of an `async` adapter are left out: they are
 * generated from its AsyncAPI document when the capability loads, which the linter does not read.
 */
function sourcesByName(document) {
  const sources = {};
  consumed(document, (adapter, path) => entries(adapter.events).forEach(({ key, value }) => {
    if (isObject(value) && typeof adapter.namespace === "string" && adapter.type !== "async") {
      sources[adapter.namespace + "." + key] = value;
    }
  }));
  return sources;
}

function checkOrderedSource(document, results) {
  const sources = sourcesByName(document);
  const contracts = new Set();
  aggregates(document, (aggregate) => entries(aggregate.events)
    .forEach(({ key }) => contracts.add(aggregate.namespace + "." + key)));
  namedFlows(document, (flowName, flow, path) => {
    const on = flow.on;
    if (!isObject(on) || (on.ordered !== "key" && on.ordered !== "partition")) {
      return;
    }
    triggerEvents(on).forEach((event) => {
      const source = sources[event];
      let problem = null;
      if (source === undefined) {
        if (contracts.has(event)) {
          problem = "event '" + event + "' is an aggregate contract, which carries no "
            + on.ordered + ": order the flow on consumed sources only.";
        }
      } else {
        const type = isObject(source.delivery) ? source.delivery.type : undefined;
        if (on.ordered === "partition" && type !== "kafka") {
          problem = "event source '" + event + "' is not a kafka source, which alone has "
            + "partitions: order it by key.";
        } else if (on.ordered === "key" && type !== "kafka" && typeof source.key !== "string") {
          problem = "event source '" + event + "' declares no key: declare the source's key, "
            + "such as the ship or the order each event is about.";
        }
      }
      if (problem !== null) {
        results.push({
          message: "The trigger of flow '" + flowName + "' is ordered by " + on.ordered + ", but "
            + problem,
          path: path.concat("on", "ordered"),
        });
      }
    });
  });
}

// schedule-*
// ---------------------------------------------------------------------------------------------

const MONTH_NAMES = ["JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV",
  "DEC"];
const DAY_NAMES = ["SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"];
const CRON_FIELDS = [
  { what: "minute", min: 0, max: 59 },
  { what: "hour", min: 0, max: 23 },
  { what: "day of month", min: 1, max: 31 },
  { what: "month", min: 1, max: 12, names: MONTH_NAMES },
  { what: "day of week", min: 0, max: 7, names: DAY_NAMES },
];
/** The most days each month has, February in a leap year. */
const MONTH_DAYS = [31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
const MIN_PERIOD_MS = 60000;

function cronNumber(text, field) {
  if (field.names) {
    const index = field.names.indexOf(text.toUpperCase());
    if (index >= 0) {
      return index + field.min;
    }
  }
  return /^[0-9]{1,4}$/.test(text) ? Number(text) : null;
}

/** The values a cron field matches, or a message saying why it is not read. */
function cronField(text, field) {
  const values = new Set();
  for (const part of text.split(",")) {
    const slash = part.indexOf("/");
    const range = slash >= 0 ? part.slice(0, slash) : part;
    let step = 1;
    if (slash >= 0) {
      step = /^[0-9]{1,4}$/.test(part.slice(slash + 1)) ? Number(part.slice(slash + 1)) : null;
      if (step === null || step < 1) {
        return "the step of '" + part + "' (" + field.what + ") is a number, at least 1";
      }
    }
    let from;
    let to;
    if (range === "*") {
      from = field.min;
      to = field.names === DAY_NAMES ? 6 : field.max;
    } else {
      const dash = range.indexOf("-");
      if (dash > 0) {
        from = cronNumber(range.slice(0, dash), field);
        to = cronNumber(range.slice(dash + 1), field);
      } else if (slash >= 0) {
        return "the step of '" + part + "' (" + field.what + ") follows * or a range";
      } else {
        from = cronNumber(range, field);
        to = from;
      }
    }
    if (from === null || to === null) {
      return "'" + part + "' (" + field.what + ") is not read: a field is *, a value, a range "
        + "(1-5), a list (1,15) or a step (*/15)";
    }
    if (from < field.min || to > field.max) {
      return "'" + part + "' (" + field.what + ") is out of " + field.min + "-" + field.max;
    }
    if (from > to) {
      return "the range '" + part + "' (" + field.what + ") ends before it starts";
    }
    for (let value = from; value <= to; value += step) {
      values.add(value);
    }
  }
  return values;
}

/** Why the engine does not read a cron expression, or `null` when it does. */
function cronProblem(cron) {
  const fields = cron.trim().split(/\s+/);
  if (cron.trim() === "" || fields.length !== 5) {
    return "a cron expression has five fields (minute, hour, day of month, month, day of week)"
      + (fields[0].startsWith("@") ? ": macros such as @daily are not read"
        : fields.length === 6 ? ": there is no seconds field" : "");
  }
  const parsed = [];
  for (let index = 0; index < 5; index++) {
    const values = cronField(fields[index], CRON_FIELDS[index]);
    if (typeof values === "string") {
      return values;
    }
    parsed.push(values);
  }
  // With a day of week beside it, a day of month that never comes still leaves the other
  const dayOfWeekOnly = !fields[2].startsWith("*") && !fields[4].startsWith("*");
  const comes = [...parsed[3]].some((month) => [...parsed[2]]
    .some((day) => day <= MONTH_DAYS[month - 1]));
  if (!comes && !dayOfWeekOnly) {
    return "its day of month never comes in its months";
  }
  return null;
}

function isTimeZone(zone) {
  if (typeof Intl === "undefined" || typeof Intl.DateTimeFormat !== "function") {
    // Without the zone data, only the shape is checked
    return /^[A-Za-z][A-Za-z0-9_+-]*(\/[A-Za-z0-9_+-]+)*$/.test(zone);
  }
  // The engine reads zone names with their case, and every part of one starts with a capital
  // (or the sign of an offset): `europe/paris` and `us/pacific` are refused there
  if (!zone.split("/").every((part) => /^[A-Z0-9+-]/.test(part))) {
    return false;
  }
  try {
    const resolved = new Intl.DateTimeFormat("en-US", { timeZone: zone }).resolvedOptions().timeZone;
    return typeof resolved !== "string" || resolved === zone
      || resolved.toLowerCase() !== zone.toLowerCase();
  } catch (error) {
    return false;
  }
}

/** Each consumed HTTP operation and aggregate flow a call step can name, with what is known. */
function callTargets(document) {
  const targets = new Map();
  consumed(document, (adapter) => {
    if (typeof adapter.namespace !== "string") {
      return;
    }
    entries(adapter.resources).forEach(({ value: resource }) => {
      if (!isObject(resource)) {
        return;
      }
      entries(resource.operations).forEach(({ key, value: operation }) => {
        const name = isObject(operation) && typeof operation.name === "string" ? operation.name : key;
        if (isObject(operation) && typeof operation.method === "string") {
          const method = operation.method.toUpperCase();
          targets.set(adapter.namespace + "." + name, {
            safe: ["GET", "HEAD", "OPTIONS"].includes(method),
            idempotent: ["GET", "HEAD", "OPTIONS", "PUT", "DELETE"].includes(method),
            how: method,
          });
        }
      });
    });
  });
  namedFlows(document, (name, flow) => {
    if (isObject(flow.semantics)) {
      const safe = flow.semantics.safe === true;
      targets.set(name, {
        safe,
        idempotent: safe || flow.semantics.idempotent === true,
        known: safe || typeof flow.semantics.idempotent === "boolean"
          || flow.semantics.safe === false,
        how: "semantics",
      });
    }
  });
  return targets;
}

function inputs(flow) {
  return entries(flow.inputParameters).filter(({ value }) => isObject(value))
    .map(({ key, value }) => ({ name: typeof value.name === "string" ? value.name : key, value }));
}

function checkSchedules(document, check, results) {
  const mode = controlMode(document);
  const targets = callTargets(document);
  namedFlows(document, (flowName, flow, path) => {
    const on = flow.on;
    if (!isObject(on) || !isObject(on.schedule)) {
      return;
    }
    const schedule = on.schedule;
    const at = path.concat("on", "schedule");
    const steps = allSteps(flow.steps, path.concat("steps"), []);
    const calls = steps.filter(({ step }) => step.type === "call" && typeof step.what === "string");
    if (check === "schedule-one-form") {
      const forms = ["cron", "everyMs"].filter((form) => schedule[form] !== undefined);
      if (forms.length !== 1) {
        results.push({
          message: "The schedule of flow '" + flowName + "' declares "
            + (forms.length === 0 ? "neither" : "both") + " cron and everyMs. Declare exactly one.",
          path: at,
        });
      }
      ["event", "events"].filter((field) => on[field] !== undefined).forEach((field) => {
        results.push({
          message: "The trigger of flow '" + flowName + "' declares schedule beside " + field
            + ": a flow starts on a schedule or on events, not both. Start a second flow on the "
            + "events, or emit an event from the scheduled flow.",
          path: path.concat("on", field),
        });
      });
    } else if (check === "schedule-cron-valid") {
      if (typeof schedule.cron === "string") {
        const problem = cronProblem(schedule.cron);
        if (problem) {
          results.push({
            message: "The cron of the schedule of flow '" + flowName + "' is not valid: " + problem
              + ".",
            path: at.concat("cron"),
          });
        }
      }
      if (typeof schedule.timezone === "string" && !isTimeZone(schedule.timezone)) {
        results.push({
          message: "The timezone '" + schedule.timezone + "' of the schedule of flow '" + flowName
            + "' is not an IANA time zone, such as Europe/Paris.",
          path: at.concat("timezone"),
        });
      }
    } else if (check === "schedule-min-period") {
      if (typeof schedule.everyMs === "number" && schedule.everyMs < MIN_PERIOD_MS) {
        results.push({
          message: "The everyMs of the schedule of flow '" + flowName + "' is " + schedule.everyMs
            + ": a schedule fires once a minute at most (" + MIN_PERIOD_MS + ").",
          path: at.concat("everyMs"),
        });
      }
    } else if (check === "schedule-inputs-bound") {
      const bound = isObject(on.with) ? Object.keys(on.with) : [];
      inputs(flow).forEach(({ name, value }) => {
        if (value.required === true && value.default === undefined && !bound.includes(name)) {
          results.push({
            message: "The required input '" + name + "' of flow '" + flowName + "' is not bound "
              + "by on.with, so its schedule could never start the flow. Bind it from the firing "
              + "(such as $.data.scheduledAt), give it a default, or make it optional.",
            path: path.concat("on"),
          });
        }
      });
    } else if (check === "schedule-no-stateful-options") {
      ["correlate", "complete", "withinMs", "onTimeout", "window", "groupBy", "debounce",
        "throttle", "maxEvents", "onOverflow", "keyTtlMs", "ordered"]
        .filter((option) => on[option] !== undefined).forEach((option) => {
          results.push({
            message: "The trigger of flow '" + flowName + "' declares schedule beside " + option
              + ", which only a trigger on events reads. Remove " + option + ".",
            path: path.concat("on", option),
          });
        });
    } else if (check === "schedule-needs-durability") {
      if (mode === "none" || mode === "memory") {
        results.push({
          message: "The schedule of flow '" + flowName + "' runs under durability mode '" + mode
            + "': each replica fires it, and a restart starts from now, so catchUp never applies. "
            + "Declare 'local', or 'distributed' for several replicas.",
          path: at,
        });
      }
    } else if (check === "schedule-replay-idempotent") {
      const replays = [schedule.catchUp === "all" ? "catchUp: all" : null,
        schedule.overlap === "allow" ? "overlap: allow" : null].filter((policy) => policy !== null);
      const own = isObject(flow.semantics) ? flow.semantics : {};
      if (replays.length === 0 || own.safe === true || own.idempotent === true) {
        return;
      }
      calls.forEach(({ step, path: stepPath }) => {
        const target = targets.get(step.what);
        if (target && target.known !== false && !target.safe && !target.idempotent) {
          results.push({
            message: "The schedule of flow '" + flowName + "' declares " + replays.join(" and ")
              + ", so its runs can repeat or overlap, but step '" + step.name + "' calls '"
              + step.what + "', which is neither safe nor idempotent (" + target.how + "). Make "
              + "the call idempotent, such as with a key from $.data.scheduledAt, or declare "
              + "semantics.idempotent on the flow once it is.",
            path: stepPath.concat("what"),
          });
        }
      });
    } else if (check === "schedule-has-effect") {
      const leaves = steps.filter(({ step }) => ["call", "emit", "script"].includes(step.type));
      const idle = leaves.length > 0 && leaves.every(({ step }) => {
        const target = step.type === "call" ? targets.get(step.what) : null;
        return target !== null && target !== undefined && target.known !== false && target.safe;
      });
      if (idle) {
        results.push({
          message: "The scheduled flow '" + flowName + "' emits no event and makes only safe "
            + "calls: its runs leave nothing behind. Emit an event with what it found, or call "
            + "the operation that acts on it.",
          path: path.concat("steps"),
        });
      }
    }
  });
}

// ---------------------------------------------------------------------------------------------
// schedulable-*: the schedules callers create at run time (schedulable flows, schedule tools)
// ---------------------------------------------------------------------------------------------

const SCHEDULABLE_BOUNDS = ["minIntervalMs", "maxPerPrincipal", "maxLifetimeMs"];
const SCHEDULABLE_FORMS = ["at", "cron", "everyMs"];
/** A read of the caller's validated token, in a template, a guard or a body marker. */
const CALLER_CLAIMS = new RegExp("(^|[^A-Za-z0-9_.$-])(this\\s*\\.\\s*)*auth\\s*(\\.\\s*this\\s*)*"
  + "(\\.\\s*claims\\b|\\[\\s*[\"']claims[\"']\\s*\\])");
/** A section over the root, in which `claims` is read relative to it. */
const CALLER_SECTION = /\{\{\s*#\s*(this\s*\.\s*)*auth\s*\}\}[^]*\{\{[^}]*\bclaims\b/;
/** The fields whose text describes rather than runs. */
const PROSE = ["description", "title", "summary", "examples", "tags"];
/** The maps whose keys are names the author gives, so that none of those is prose. */
const NAMES = ["inputParameters", "outputParameters", "outParameters", "properties", "mappings",
  "fields", "documents", "operations", "resources", "procedures", "tools", "steps"];
/** The fields whose value is the author's own, at any depth: nothing in it is prose. */
const VALUES = ["with", "body", "data", "value", "const", "default", "arguments", "headers",
  "tokenRequestParameters"];

/** Whether a declaration reads the caller's token in anything but its prose. */
function readsCaller(node, skipped, names = false, values = false) {
  if (typeof node === "string") {
    return CALLER_CLAIMS.test(node) || CALLER_SECTION.test(node);
  }
  if (Array.isArray(node)) {
    return node.some((item) => readsCaller(item, [], false, values));
  }
  if (isObject(node)) {
    return Object.entries(node).some(([key, value]) => CALLER_CLAIMS.test(key)
      || ((names || values || !PROSE.includes(key)) && !skipped.includes(key)
        && readsCaller(value, [], !names && NAMES.includes(key),
          values || (!names && VALUES.includes(key)))));
  }
  return false;
}

/** The consumed adapters, by namespace. */
function consumedByNamespace(document) {
  const adapters = new Map();
  consumed(document, (adapter) => {
    if (typeof adapter.namespace === "string") {
      adapters.set(adapter.namespace, adapter);
    }
  });
  return adapters;
}

/** Whether a call of `operation` on a consumed adapter reads the caller's token. */
function consumedReadsCaller(adapter, operation) {
  let listed = false;
  let reads = false;
  if (adapter.resources !== undefined) {
    listed = true;
    entries(adapter.resources).forEach(({ value: resource }) => {
      if (!isObject(resource)) {
        return;
      }
      entries(resource.operations).forEach(({ key, value: declared }) => {
        const name = isObject(declared) && typeof declared.name === "string" ? declared.name : key;
        if (name === operation && (readsCaller(declared, []) || readsCaller(resource, ["operations"]))) {
          reads = true;
        }
      });
    });
  }
  if (adapter.tools !== undefined) {
    listed = true;
    entries(adapter.tools).forEach(({ key, value: tool }) => {
      const name = isObject(tool) && typeof tool.name === "string" ? tool.name : key;
      if (name === operation && readsCaller(tool, [])) {
        reads = true;
      }
    });
  }
  // What the adapter sets on every call; all of it when its operations are not listed
  return reads || readsCaller(adapter, listed ? ["resources", "tools", "events", "webhooks"] : []);
}

/** What a flow calls: its own `call`, and the `what` of its call steps, nested ones included. */
function calledBy(flow, path) {
  const called = [];
  if (typeof flow.call === "string") {
    called.push({ what: flow.call, path: path.concat("call") });
  }
  allSteps(flow.steps, path.concat("steps"), [])
    .filter(({ step }) => step.type === "call" && typeof step.what === "string")
    .forEach(({ step, path: stepPath }) => called.push({ what: step.what, path: stepPath.concat("what") }));
  return called;
}

/** What a flow reaches that reads the caller's token, or null. */
function reachesCaller(flowName, all, adapters, visited) {
  const found = all.get(flowName);
  if (!found || visited.has(flowName)) {
    return null;
  }
  visited.add(flowName);
  if (readsCaller(found.flow, [])) {
    return "flow '" + flowName + "'";
  }
  for (const { what } of calledBy(found.flow, found.path)) {
    if (all.has(what)) {
      const deeper = reachesCaller(what, all, adapters, visited);
      if (deeper !== null) {
        return deeper;
      }
      continue;
    }
    const dot = what.indexOf(".");
    const adapter = dot > 0 ? adapters.get(what.substring(0, dot)) : undefined;
    if (adapter && !visited.has("consumed:" + what)) {
      visited.add("consumed:" + what);
      if (consumedReadsCaller(adapter, what.substring(dot + 1))) {
        return "consumed operation '" + what + "'";
      }
    }
  }
  return null;
}

/** The first step that asks a caller which a flow reaches, itself or through a flow it calls. */
function reachesAsking(flowName, all, visited) {
  const found = all.get(flowName);
  if (!found || visited.has(flowName)) {
    return null;
  }
  visited.add(flowName);
  const asking = allSteps(found.flow.steps, found.path.concat("steps"), [])
    .find(({ step }) => ["elicit", "sample", "roots"].includes(step.type));
  if (asking) {
    return asking.step.type + " step '" + asking.step.name + "' of flow '" + flowName + "'";
  }
  for (const { what } of calledBy(found.flow, found.path)) {
    const deeper = all.has(what) ? reachesAsking(what, all, visited) : null;
    if (deeper !== null) {
      return deeper;
    }
  }
  return null;
}

/** Each exposed MCP adapter, with its path. */
function mcpAdapters(document, visit) {
  const scan = (exposes, basePath) => entries(exposes).forEach(({ key, value }) => {
    if (isObject(value) && value.type === "mcp") {
      visit(value, basePath.concat(key));
    }
  });
  scan(document.exposes, ["exposes"]);
  scan(document.capability && document.capability.exposes, ["capability", "exposes"]);
}

/** Whether an MCP adapter validates OAuth 2.1 tokens: stdio runs no authentication. */
function validatesTokens(adapter) {
  return adapter.transport !== "stdio" && isObject(adapter.authentication)
    && adapter.authentication.type === "oauth2";
}

/** Whether a trusted gateway forwards who is calling an MCP adapter: stdio has none. */
function trustsForwarded(adapter) {
  return adapter.transport !== "stdio" && isObject(adapter.trust)
    && adapter.trust.mode === "forwarded";
}

/**
 * Whether an MCP adapter learns who is calling, from a token or from a trusted gateway. With both,
 * the token may be the gateway's own, the same for all its callers.
 */
function namesCallers(adapter) {
  return validatesTokens(adapter) !== trustsForwarded(adapter);
}

/** Why an MCP adapter cannot tell its callers apart. */
function whyUnnamed(adapter) {
  if (adapter.transport === "stdio") {
    return "its transport, stdio, authenticates nobody";
  }
  if (validatesTokens(adapter)) {
    return "with both 'authentication: oauth2' and 'trust' with mode 'forwarded', it cannot tell a "
      + "caller's token from the gateway's own";
  }
  return isObject(adapter.authentication)
    ? "its authentication, '" + adapter.authentication.type
      + "', is one credential that names no caller"
    : "it declares no authentication that names them";
}

function controlDurability(document) {
  const scan = (exposes) => entries(exposes).map(({ value }) => value)
    .find((adapter) => isObject(adapter) && adapter.type === "control");
  const control = scan(document.exposes) || scan(document.capability && document.capability.exposes);
  return control && isObject(control.durability) ? control.durability : {};
}

/**
 * Whether the durability of what the document declares is declared in another one: a standalone
 * `aggregates` file, or a capability that imports adapters and shows no control port.
 */
function durabilityElsewhere(document) {
  if (!isObject(document.capability)) {
    return true;
  }
  const exposes = entries(document.capability.exposes).map(({ value }) => value).filter(isObject);
  return !exposes.some((adapter) => adapter.type === "control")
    && exposes.some((adapter) => typeof adapter.from === "string");
}

/** The namespaces of the aggregates imported from another file, whose flows are not seen here. */
function importedAggregates(document) {
  const imported = new Set();
  const declared = isObject(document.capability) ? document.capability.aggregates : null;
  entries(declared).forEach(({ value: aggregate }) => {
    if (isObject(aggregate) && typeof aggregate.import === "string") {
      imported.add(typeof aggregate.as === "string" ? aggregate.as : aggregate.import);
    }
  });
  return imported;
}

function checkSchedulable(document, check, results) {
  const all = new Map();
  namedFlows(document, (name, flow, path) => all.set(name, { flow, path }));
  const schedulable = [...all.entries()].filter(([, { flow }]) => isObject(flow.schedulable));
  if (check === "schedulable-bounds-declared") {
    schedulable.forEach(([name, { flow, path }]) => {
      const at = path.concat("schedulable");
      const missing = SCHEDULABLE_BOUNDS.filter((bound) => !Number.isInteger(flow.schedulable[bound]));
      if (missing.length > 0) {
        results.push({
          message: "Flow '" + name + "' is schedulable without " + missing.join(", ")
            + ": the three bounds (minIntervalMs, maxPerPrincipal, maxLifetimeMs) are required, so "
            + "that a caller never creates more, more frequent or longer-lived schedules than you "
            + "allow.",
          path: at,
        });
      }
      const forms = flow.schedulable.forms;
      if (!Array.isArray(forms) || forms.length === 0
          || forms.some((form) => !SCHEDULABLE_FORMS.includes(form))) {
        results.push({
          message: "Flow '" + name + "' is schedulable without the forms a schedule may take: "
            + "list one or more of at, cron and everyMs in schedulable.forms.",
          path: Array.isArray(forms) ? at.concat("forms") : at,
        });
      }
    });
  } else if (check === "schedulable-needs-durability") {
    if (durabilityElsewhere(document)) {
      return;
    }
    const durability = controlDurability(document);
    const mode = typeof durability.mode === "string" ? durability.mode : "none";
    const sealed = typeof durability.sealingKey === "string" && durability.sealingKey.trim() !== "";
    schedulable.forEach(([name, { path }]) => {
      if (mode !== "local" && mode !== "distributed") {
        results.push({
          message: "Flow '" + name + "' is schedulable, and the schedules callers create are kept "
            + "in the durability store, which mode '" + mode + "' does not keep across a restart. "
            + "Declare durability.mode 'local', or 'distributed' for several replicas.",
          path: path.concat("schedulable"),
        });
      } else if (!sealed) {
        results.push({
          message: "Flow '" + name + "' is schedulable, and the inputs of the schedules callers "
            + "create are stored encrypted under durability.sealingKey, which is not declared: the "
            + "next start could not open them. Declare durability.sealingKey from a binding.",
          path: path.concat("schedulable"),
        });
      }
    });
  } else if (check === "schedulable-needs-service-identity") {
    const adapters = consumedByNamespace(document);
    schedulable.forEach(([name, { path }]) => {
      const reading = reachesCaller(name, all, adapters, new Set());
      if (reading !== null) {
        results.push({
          message: "Flow '" + name + "' is schedulable, and a scheduled run has no caller, but "
            + reading + " reads the caller's token (auth.claims). A scheduled run calls upstream "
            + "with the consumed adapter's own credentials: bind who created the schedule with "
            + "schedulable.with ($.data.principal.subject, with $.data.principal.issuer and "
            + "$.data.principal.adapter to tell apart the same subject of two issuers or "
            + "adapters) instead, as a required input: a creator whose token names no subject is "
            + "then refused.",
          path: path.concat("schedulable"),
        });
      }
      const asking = reachesAsking(name, all, new Set());
      if (asking !== null) {
        results.push({
          message: "Flow '" + name + "' is schedulable, and a scheduled run has no caller, but it "
            + "reaches " + asking + ", which asks the caller: ask in a flow an exposed tool calls.",
          path: path.concat("schedulable"),
        });
      }
    });
  } else if (check === "schedulable-inputs") {
    schedulable.forEach(([name, { flow, path }]) => {
      const declared = inputs(flow);
      const bound = isObject(flow.schedulable.with) ? Object.keys(flow.schedulable.with) : [];
      bound.filter((key) => !declared.some((input) => input.name === key)).forEach((key) => {
        results.push({
          message: "The schedulable.with of flow '" + name + "' binds '" + key + "', which is not "
            + "an input of the flow. Declare it in inputParameters or remove it.",
          path: path.concat("schedulable", "with", key),
        });
      });
      declared.forEach((input) => {
        if (input.name === "schedule" && !bound.includes("schedule")) {
          results.push({
            message: "Flow '" + name + "' is schedulable and has an input named 'schedule', the "
              + "name of the argument that says when it runs. Rename the input.",
            path: path.concat("inputParameters", input.name),
          });
        }
        if (input.value.type === "file") {
          results.push({
            message: "Flow '" + name + "' is schedulable and takes a file ('" + input.name
              + "'): a schedule cannot keep a file.",
            path: path.concat("inputParameters", input.name),
          });
        }
      });
    });
  } else if (check === "schedulable-tool-target" || check === "schedulable-list-cancel"
      || check === "schedulable-needs-named-caller" || check === "schedulable-confirm-unsafe") {
    const targets = callTargets(document);
    mcpAdapters(document, (adapter, adapterPath) => {
      const creating = entries(adapter.tools)
        .filter(({ value }) => isObject(value) && typeof value.schedule === "string");
      if (check === "schedulable-tool-target") {
        const imported = importedAggregates(document);
        creating.forEach(({ key, value: tool }) => {
          if (isObject(tool.hints) && tool.hints.readOnly === true) {
            results.push({
              message: "MCP tool '" + key + "' creates schedules and declares 'hints.readOnly: "
                + "true': creating a schedule writes, and arranges for its flow to run. Remove "
                + "the hint.",
              path: adapterPath.concat("tools", key, "hints", "readOnly"),
            });
          }
          const target = all.get(tool.schedule);
          // A standalone `exposes` file, or an imported aggregate: the flow is declared elsewhere
          if (!target && (!isObject(document.capability)
              || imported.has(tool.schedule.split(".")[0]))) {
            return;
          }
          if (!target || !isObject(target.flow.schedulable)) {
            results.push({
              message: "MCP tool '" + key + "' schedules '" + tool.schedule + "', which is "
                + (target ? "a flow that does not declare 'schedulable': the flow's author decides "
                  + "whether callers may schedule it, and within which bounds."
                  : "not an aggregate flow."),
              path: adapterPath.concat("tools", key, "schedule"),
            });
          }
        });
      } else if (check === "schedulable-list-cancel") {
        const schedules = adapter.schedules;
        if (creating.length > 0 && (!isObject(schedules) || typeof schedules.list !== "string"
            || typeof schedules.cancel !== "string")) {
          results.push({
            message: "MCP tool '" + creating[0].key + "' creates schedules, but its adapter does "
              + "not declare schedules.list and schedules.cancel: a caller that can create a "
              + "schedule must be able to see and cancel it.",
            path: isObject(schedules) ? adapterPath.concat("schedules")
              : adapterPath.concat("tools", creating[0].key, "schedule"),
          });
        } else if (isObject(schedules)) {
          const declared = isObject(adapter.tools) ? Object.keys(adapter.tools) : [];
          if (schedules.list === schedules.cancel) {
            results.push({
              message: "schedules.list and schedules.cancel name the same tool '" + schedules.list
                + "'. Give each a name of its own.",
              path: adapterPath.concat("schedules", "cancel"),
            });
          }
          ["list", "cancel"].forEach((field) => {
            if (declared.includes(schedules[field])) {
              results.push({
                message: "schedules." + field + " names the tool '" + schedules[field] + "', which "
                  + "'tools' already declares: the list and cancel tools are generated, under "
                  + "names of their own.",
                path: adapterPath.concat("schedules", field),
              });
            }
          });
          if (typeof schedules.adminScope === "string" && validatesTokens(adapter)
              && trustsForwarded(adapter)) {
            results.push({
              message: "schedules.adminScope does not go with 'trust' with mode 'forwarded': the "
                + "scopes may be those of the gateway's own token, which would make each of its "
                + "callers an administrator.",
              path: adapterPath.concat("schedules", "adminScope"),
            });
          } else if (typeof schedules.adminScope === "string" && !validatesTokens(adapter)) {
            results.push({
              message: "schedules.adminScope needs 'authentication: oauth2' on the adapter, over "
                + "HTTP: a scope is read from the caller's validated token.",
              path: adapterPath.concat("schedules", "adminScope"),
            });
          } else if (typeof schedules.adminScope === "string"
              && !(Array.isArray(adapter.authentication.scopes)
                && adapter.authentication.scopes.includes(schedules.adminScope))) {
            results.push({
              message: "schedules.adminScope is '" + schedules.adminScope + "', which is not "
                + "listed in 'authentication.scopes': list it, so that clients learn of it.",
              path: adapterPath.concat("schedules", "adminScope"),
            });
          }
          if (creating.length === 0) {
            results.push({
              message: "The adapter declares 'schedules', but none of its tools creates one: give "
                + "a tool 'schedule: <namespace>.<flow>', or remove 'schedules'.",
              path: adapterPath.concat("schedules"),
            });
          }
        }
      } else if (check === "schedulable-needs-named-caller") {
        const schedules = adapter.schedules;
        if (creating.length === 0 && !isObject(schedules)) {
          return;
        }
        const shared = isObject(schedules) && schedules.sharedOwner === true;
        const named = namesCallers(adapter);
        if (!named && !shared) {
          results.push({
            message: "MCP adapter '" + adapter.namespace + "' lets callers create, list and cancel "
              + "schedules, but " + whyUnnamed(adapter) + ": all of them would be one owner, so "
              + "each would see and cancel the others' schedules, inputs included, and they would "
              + "share one maxPerPrincipal. " + (validatesTokens(adapter)
                ? "Keep one of the two: remove 'trust' when each caller sends their own token, or "
                  + "authenticate the gateway another way, such as 'bearer', when it forwards the "
                  + "caller. If "
                : "Declare 'authentication: oauth2' on the adapter, over HTTP, or 'trust' with "
                  + "mode 'forwarded' behind a gateway that names the caller. If ")
              + "a single agent uses this adapter, or its callers may manage each other's "
              + "schedules, declare 'schedules.sharedOwner: true'.",
            path: isObject(schedules) ? adapterPath.concat("schedules")
              : adapterPath.concat("tools", creating[0].key, "schedule"),
          });
        } else if (named && shared) {
          results.push({
            message: "MCP adapter '" + adapter.namespace + "' declares 'schedules.sharedOwner: "
              + "true', but its authentication names each caller, who owns their own schedules. "
              + "Remove 'sharedOwner': it is for an adapter that cannot tell its callers apart.",
            path: adapterPath.concat("schedules", "sharedOwner"),
          });
        }
      } else {
        creating.forEach(({ key, value: tool }) => {
          const target = all.get(tool.schedule);
          if (!target || !isObject(target.flow.schedulable)
              || (isObject(tool.hints) && tool.hints.destructive === true)
              || (isObject(target.flow.semantics) && target.flow.semantics.safe === true)) {
            return;
          }
          const unsafe = calledBy(target.flow, target.path).find(({ what }) => {
            const known = targets.get(what);
            return known && known.known !== false && !known.safe;
          });
          if (unsafe) {
            results.push({
              message: "MCP tool '" + key + "' lets a caller schedule flow '" + tool.schedule
                + "', which calls '" + unsafe.what + "', not a safe operation ("
                + targets.get(unsafe.what).how + "), and nothing asks a person first. Declare "
                + "hints.destructive: true on the tool so the client asks for confirmation, or "
                + "semantics.safe on the flow if its runs change nothing.",
              path: adapterPath.concat("tools", key),
            });
          }
        });
      }
    });
  }
}
