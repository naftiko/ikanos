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
 *                       the secret is written into the capability rather than read from a binding.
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
