/**
 * Spectral custom function: body-markers
 *
 * Checks the `$onlyIf`, `$first` and `$keep` markers of the structured JSON body
 * data of consumed HTTP operations (#1132), as the engine does when the
 * capability loads and in `ikanos validate` (`JsonBodyMarkers.findErrors`,
 * `ConsumedTemplateValidator` and `BodyConditionValidator`).
 * `functionOptions.check` picks the rule:
 *
 * - `markers` (`ikanos-body-markers`): an `$onlyIf` names an input or a caller
 *   claim (`auth.claims.<name>`) without braces, a dashed input in snake_case,
 *   and is not on the root object; `$keep` is `true`; an object whose `$first`
 *   is a list has no other member, and its list holds objects, none after a
 *   variant without `$onlyIf`; the field names of a `formUrlEncoded` body are
 *   no markers.
 * - `ambiguous` (`ikanos-body-onlyif-ambiguous`): an `$onlyIf` does not match
 *   more than one input of an MCP tool, a REST operation or an aggregate flow
 *   that calls the operation, such as `is_admin` for `is_admin` and `is-admin`.
 * - `unknown` (`ikanos-body-onlyif-unknown-input`): an `$onlyIf` that is not a
 *   dotted path names an input of such a caller; otherwise its object is never
 *   sent from it.
 *
 * As in the engine, only a caller with a `call` and no `steps` or `ref` is
 * checked: its inputs are its own, its `with` keys and the inputs of the
 * consumed adapter, resource and operation. A caller that takes inputs from
 * `inputParameterSets`, whose inputs are only known once the sets are
 * expanded, is left to the engine.
 */
export default function bodyMarkers(targetVal, opts) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const check = opts && opts.check;
  const results = [];
  const bodies = consumedBodies(targetVal);
  if (check === "ambiguous" || check === "unknown") {
    checkConditions(targetVal, bodies, check, results);
    return results;
  }
  for (const body of bodies) {
    checkMarkers(body, results);
  }
  return results;
}

const ONLY_IF = "$onlyIf";
const FIRST = "$first";
const KEEP = "$keep";
const NAME = /^[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)*$/;
const CLAIM = /^auth\.claims\.[^ \t\n\x0B\f\r{}]+$/;

/** The body of each consumed HTTP operation, with its location and its inputs. */
function consumedBodies(document) {
  const bodies = [];
  collectBodies(document.consumes, ["consumes"], bodies);
  if (isObject(document.capability)) {
    collectBodies(document.capability.consumes, ["capability", "consumes"], bodies);
  }
  return bodies;
}

function collectBodies(consumes, basePath, bodies) {
  if (!Array.isArray(consumes)) {
    return;
  }
  consumes.forEach((adapter, index) => {
    if (!isObject(adapter) || (adapter.type !== undefined && adapter.type !== "http")
        || !isObject(adapter.resources)) {
      return;
    }
    for (const [resourceName, resource] of Object.entries(adapter.resources)) {
      if (!isObject(resource) || !isObject(resource.operations)) {
        continue;
      }
      for (const [name, operation] of Object.entries(resource.operations)) {
        if (!isObject(operation) || !isObject(operation.body)) {
          continue;
        }
        bodies.push({
          operation: adapter.namespace + "." + name,
          body: operation.body,
          path: [...basePath, index, "resources", resourceName, "operations", name, "body"],
          inputs: [...names(adapter.inputParameters), ...names(resource.inputParameters),
            ...names(operation.inputParameters)],
        });
      }
    }
  });
}

// ── markers ────────────────────────────────────────────────────────────────────

function checkMarkers(entry, results) {
  const where = entry.operation + " body";
  const body = entry.body;
  const data = body.data;
  const type = String(body.type === undefined ? "json" : body.type).toLowerCase();
  if (type === "formurlencoded") {
    if (isObject(data)) {
      for (const key of Object.keys(data)) {
        if (isMarker(key)) {
          results.push({
            message: where + ": " + key + " applies to structured json data only: a form"
              + " field cannot be named " + key,
            path: [...entry.path, "data", key],
          });
        }
      }
    }
    return;
  }
  if (type === "multipartform" || !(isObject(data) || Array.isArray(data))) {
    return;
  }
  check(data, [], (pointer, nodePath, message) => results.push({
    message: where + " " + (pointer === "" ? "/" : pointer) + ": " + message,
    path: [...entry.path, "data", ...nodePath],
  }));
}

/** As the engine's `JsonBodyMarkers.check`: `report(pointer, nodePath, message)`. */
function check(data, nodePath, report) {
  const pointer = nodePath.length === 0 ? "" : "/" + nodePath.join("/");
  if (isObject(data)) {
    if (nodePath.length === 0 && has(data, ONLY_IF)) {
      report(pointer, nodePath, "$onlyIf cannot be on the root object, since the body is always"
        + " sent; put it on a member" + sendAsData(ONLY_IF));
    }
    checkObject(data, pointer, nodePath, report);
    for (const [key, value] of Object.entries(data)) {
      if (key === FIRST && Array.isArray(value)) {
        value.forEach((variant, index) => check(variant, [...nodePath, FIRST, index], report));
      } else if (!isMarkerIn(data, key)) {
        check(value, [...nodePath, key], report);
      }
    }
  } else if (Array.isArray(data)) {
    data.forEach((item, index) => check(item, [...nodePath, index], report));
  }
}

function checkObject(object, pointer, nodePath, report) {
  if (has(object, ONLY_IF)) {
    const error = nameError(object[ONLY_IF]);
    if (error !== null) {
      report(pointer, [...nodePath, ONLY_IF], error + sendAsData(ONLY_IF));
    }
  }
  if (has(object, KEEP) && object[KEEP] !== true) {
    report(pointer, [...nodePath, KEEP], "$keep must be true; leave it out otherwise"
      + sendAsData(KEEP));
  }
  if (!isChoice(object)) {
    return; // a $first that is not a list is data, such as a MongoDB accumulator
  }
  if (Object.keys(object).length > 1) {
    report(pointer, nodePath, "an object with $first has no other member; put $onlyIf, $keep and"
      + " the members in its variants" + sendAsData(FIRST));
  }
  const variants = object[FIRST];
  if (variants.length === 0) {
    report(pointer, [...nodePath, FIRST], "$first must be a non-empty list of objects"
      + sendAsData(FIRST));
    return;
  }
  let fallbackSeen = false;
  variants.forEach((variant, index) => {
    const at = [...nodePath, FIRST, index];
    if (!isObject(variant)) {
      report("/" + at.join("/"), at, "a $first variant must be an object" + sendAsData(FIRST));
      return;
    }
    if (fallbackSeen) {
      report("/" + at.join("/"), at, "never used, since a variant before it has no $onlyIf");
    }
    if (!has(variant, ONLY_IF)) {
      fallbackSeen = true;
    }
  });
}

/** Why `name` cannot be the value of an `$onlyIf`, or null when it can. */
function nameError(name) {
  if (typeof name !== "string" || !(NAME.test(name) || CLAIM.test(name))) {
    return "$onlyIf must name an input, without braces, such as '$onlyIf: silent'";
  }
  if (CLAIM.test(name)) {
    return null;
  }
  const head = headOf(name);
  return head.includes("-")
    ? "$onlyIf names a dashed input in snake_case, as a step guard does: '" + name
      + "' is written with '-': write it '" + head.replace(/-/g, "_")
      + name.substring(head.length) + "'"
    : null;
}

function sendAsData(marker) {
  return "; write $" + marker + " to send a member named " + marker;
}

function isMarker(key) {
  return key === ONLY_IF || key === FIRST || key === KEEP;
}

function isMarkerIn(object, key) {
  return key === ONLY_IF || key === KEEP || (key === FIRST && isChoice(object));
}

function isChoice(object) {
  return Array.isArray(object[FIRST]);
}

// ── conditions ─────────────────────────────────────────────────────────────────

function checkConditions(document, bodies, check, results) {
  const byOperation = new Map();
  for (const body of bodies) {
    const conditions = new Set();
    collectConditions(body.body.data, conditions);
    if (conditions.size > 0) {
      byOperation.set(body.operation, { conditions, inputs: body.inputs });
    }
  }
  if (byOperation.size === 0) {
    return;
  }
  for (const caller of callers(document)) {
    const call = callOf(caller.node);
    const body = call && byOperation.get(call.operation);
    if (!body) {
      continue;
    }
    const inputs = new Set([...caller.inputs, ...keys(caller.node.with), ...keys(call.with),
      ...body.inputs]);
    for (const name of body.conditions) {
      const head = headOf(name);
      const matches = matchesOf(inputs, head);
      const marker = caller.label + " calls " + call.operation + ", whose body has '"
        + ONLY_IF + ": " + name + "'";
      if (check === "ambiguous" && matches.length > 1) {
        results.push({
          message: marker + ", but '" + head + "' matches more than one name ("
            + matches.join(", ") + "), since '-' is written '_': rename one of them",
          path: [...caller.path, "call"],
        });
      } else if (check === "unknown" && !name.includes(".") && matches.length === 0) {
        results.push({
          message: marker + ", but '" + name + "' is not one of its inputs: that object is never"
            + " sent from it",
          path: [...caller.path, "call"],
        });
      }
    }
  }
}

/** The names the `$onlyIf` markers of body data hold, as the engine's `conditions`. */
function collectConditions(data, names) {
  if (isObject(data)) {
    if (typeof data[ONLY_IF] === "string") {
      names.add(data[ONLY_IF]);
    }
    for (const [key, value] of Object.entries(data)) {
      if (key !== ONLY_IF) {
        collectConditions(value, names);
      }
    }
  } else if (Array.isArray(data)) {
    data.forEach((item) => collectConditions(item, names));
  }
}

/** The MCP tools, REST operations and aggregate flows that call an operation directly. */
function callers(document) {
  const found = [];
  const exposes = [];
  if (Array.isArray(document.exposes)) {
    document.exposes.forEach((server, index) => exposes.push([server, ["exposes", index]]));
  }
  if (isObject(document.capability) && Array.isArray(document.capability.exposes)) {
    document.capability.exposes.forEach((server, index) =>
      exposes.push([server, ["capability", "exposes", index]]));
  }
  for (const [server, path] of exposes) {
    if (!isObject(server)) {
      continue;
    }
    if (server.type === "mcp" && isObject(server.tools)) {
      for (const [name, tool] of Object.entries(server.tools)) {
        if (direct(tool) && !has(tool, "inputParameterSets")) {
          found.push({ node: tool, path: [...path, "tools", name], inputs: names(tool.inputParameters),
            label: "MCP tool '" + name + "' in '" + server.namespace + "'" });
        }
      }
    } else if (server.type === "rest" && isObject(server.resources)) {
      for (const [resourceName, resource] of Object.entries(server.resources)) {
        if (!isObject(resource) || !isObject(resource.operations)
            || has(resource, "inputParameterSets")) {
          continue;
        }
        for (const [name, operation] of Object.entries(resource.operations)) {
          if (direct(operation) && !has(operation, "inputParameterSets")) {
            found.push({
              node: operation,
              path: [...path, "resources", resourceName, "operations", name],
              inputs: [...names(server.inputParameters), ...names(resource.inputParameters),
                ...names(operation.inputParameters)],
              label: "REST operation '" + operation.method + " " + resource.path + "' in '"
                + server.namespace + "'",
            });
          }
        }
      }
    }
  }
  const aggregates = [];
  if (Array.isArray(document.aggregates)) {
    document.aggregates.forEach((aggregate, index) =>
      aggregates.push([aggregate, ["aggregates", index]]));
  }
  if (isObject(document.capability) && isObject(document.capability.aggregates)) {
    for (const [key, aggregate] of Object.entries(document.capability.aggregates)) {
      aggregates.push([aggregate, ["capability", "aggregates", key]]);
    }
  }
  for (const [aggregate, path] of aggregates) {
    if (!isObject(aggregate) || !isObject(aggregate.flows)) {
      continue;
    }
    for (const [name, flow] of Object.entries(aggregate.flows)) {
      if (direct(flow) && !has(flow, "inputParameterSets")) {
        found.push({ node: flow, path: [...path, "flows", name], inputs: names(flow.inputParameters),
          label: "aggregate '" + aggregate.namespace + "' flow '" + name + "'" });
      }
    }
  }
  return found;
}

/** Whether a unit calls an operation itself: a `call`, no `steps` and no `ref`. */
function direct(unit) {
  return isObject(unit) && unit.call !== undefined && unit.ref === undefined
    && !(isObject(unit.steps) && Object.keys(unit.steps).length > 0)
    && !(Array.isArray(unit.steps) && unit.steps.length > 0);
}

/** A `call`, written as the operation or as an object with `operation` and `with`. */
function callOf(unit) {
  if (typeof unit.call === "string") {
    return { operation: unit.call, with: undefined };
  }
  if (isObject(unit.call) && typeof unit.call.operation === "string") {
    return { operation: unit.call.operation, with: unit.call.with };
  }
  return null;
}

/**
 * The declared names `name` reads, as the engine's `GuardNames.matches`: the
 * name itself, and each dashed name whose snake form it is.
 */
function matchesOf(declared, name) {
  if (!name.includes("_")) {
    return declared.has(name) ? [name] : [];
  }
  return [...declared]
    .filter((candidate) => candidate === name
      || (candidate.includes("-") && candidate.replace(/-/g, "_") === name))
    .sort();
}

function headOf(path) {
  const dot = path.indexOf(".");
  return dot < 0 ? path : path.substring(0, dot);
}

/** The names of input parameters, declared as a map or as a list of named parameters. */
function names(parameters) {
  if (Array.isArray(parameters)) {
    return parameters.filter((p) => isObject(p) && typeof p.name === "string").map((p) => p.name);
  }
  return isObject(parameters) ? Object.keys(parameters) : [];
}

function keys(value) {
  return isObject(value) ? Object.keys(value) : [];
}

function has(object, key) {
  return Object.prototype.hasOwnProperty.call(object, key);
}

function isObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}
