/**
 * Spectral custom function: body-markers
 *
 * Checks the `$onlyIf`, `$first`, `$keep` and `$inputs` markers of the structured JSON body
 * data of consumed HTTP operations (#1132), and of the operations of a `type: oas`
 * adapter that shape their body (#1427), as the engine does when the capability
 * loads and in `ikanos validate` (`JsonBodyMarkers.findErrors`,
 * `ConsumedTemplateValidator` and `BodyConditionValidator`).
 * `functionOptions.check` picks the rule:
 *
 * - `markers` (`ikanos-body-markers`): an `$onlyIf` names an input or a caller
 *   claim (`auth.claims.<name>`) without braces, a dashed input in snake_case,
 *   and is not on the root object; `$keep` is `true`; an object whose `$first`
 *   is a list has no other member, and its list holds objects, none after a
 *   variant without `$onlyIf`; `$inputs` (#1511) is a non-empty list of input
 *   names without braces or dots, each listed once and none the key of
 *   another member of its object; the field names of a `formUrlEncoded` body
 *   are no markers.
 * - `ambiguous` (`ikanos-body-onlyif-ambiguous`): an `$onlyIf` does not match
 *   more than one input of an MCP tool, a REST operation or an aggregate flow
 *   that calls the operation, such as `is_admin` for `is_admin` and `is-admin`.
 * - `unknown` (`ikanos-body-onlyif-unknown-input`): an `$onlyIf` that is not a
 *   dotted path names an input of such a caller; otherwise its object is never
 *   sent from it. Not on a `type: oas` operation: its contract file, out of reach
 *   of a rule, gives it inputs too.
 * - `cache` (`ikanos-body-onlyif-claims-cache-public`): an MCP resource whose
 *   results are `cacheScope: public` does not call, directly or through
 *   aggregate flows, a consumed adapter whose body has an `$onlyIf` on a caller
 *   claim (`McpCallHandlersFactory.readsCallerClaims`, #998).
 *
 * As in the engine, only a caller with a `call` and no `steps` or `ref` is
 * checked, or an MCP tool with none of `call`, `steps`, `ref` or mock outputs,
 * which calls the consumed operation of its name: its inputs are its own
 * (with those of the `inputParameterSets` it lists, from the `definitions` of
 * its adapter or aggregate, as the engine expands them), its `with` keys and
 * the inputs of the consumed adapter, resource and operation.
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
  if (check === "cache") {
    checkCache(targetVal, bodies, results);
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
const INPUTS = "$inputs";
const INPUT_NAME = /^[A-Za-z0-9_-]+$/;
const NAME = /^[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)*$/;
const CLAIM = /^auth\.claims\.[^ \t\n\x0B\f\r{}]+$/;

/**
 * The body of each consumed HTTP operation, and of each `type: oas` operation
 * that shapes its body, with its location and its declared inputs.
 */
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
    if (!isObject(adapter)) {
      return;
    }
    if (adapter.type === "oas") {
      // Expanded into an HTTP adapter at load time, one operation per key (#1417)
      for (const [name, operation] of entriesOf(adapter.operations)) {
        if (isObject(operation) && isObject(operation.body)) {
          bodies.push({
            operation: adapter.namespace + "." + name,
            body: operation.body,
            path: [...basePath, index, "operations", name, "body"],
            inputs: [...names(adapter.inputParameters), ...names(operation.inputParameters)],
            contractInputs: true,
          });
        }
      }
      return;
    }
    if ((adapter.type !== undefined && adapter.type !== "http") || !isObject(adapter.resources)) {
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
          contractInputs: false,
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
  if (has(object, INPUTS)) {
    const error = inputsError(object);
    if (error !== null) {
      report(pointer, [...nodePath, INPUTS], error + sendAsData(INPUTS));
    }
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

/** As the engine's `JsonBodyMarkers.inputsError`: why `$inputs` is misused, or null. */
function inputsError(object) {
  const names = object[INPUTS];
  if (!Array.isArray(names) || names.length === 0) {
    return "$inputs must be a non-empty list of input names, such as '$inputs: [name, email]'";
  }
  const seen = new Set();
  for (const name of names) {
    if (typeof name !== "string" || !INPUT_NAME.test(name)) {
      return "$inputs lists input names, without braces or dots, such as"
        + " '$inputs: [name, email]'";
    }
    if (seen.has(name)) {
      return "$inputs lists '" + name + "' twice";
    }
    seen.add(name);
  }
  for (const key of Object.keys(object)) {
    const member = key.startsWith("$$") ? key.substring(1) : key;
    if (!isMarkerIn(object, key) && seen.has(member)) {
      return "$inputs lists '" + member + "', which is also a member of the object";
    }
  }
  return null;
}

function sendAsData(marker) {
  return "; write $" + marker + " to send a member named " + marker;
}

function isMarker(key) {
  return key === ONLY_IF || key === FIRST || key === KEEP || key === INPUTS;
}

function isMarkerIn(object, key) {
  return key === ONLY_IF || key === KEEP || key === INPUTS
    || (key === FIRST && isChoice(object));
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
      byOperation.set(body.operation, { conditions, inputs: body.inputs,
        contractInputs: body.contractInputs });
    }
  }
  if (byOperation.size === 0) {
    return;
  }
  for (const caller of callers(document)) {
    const call = caller.call;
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
          path: caller.at,
        });
      } else if (check === "unknown" && !name.includes(".") && matches.length === 0
          && !body.contractInputs) {
        results.push({
          message: marker + ", but '" + name + "' is not one of its inputs: that object is never"
            + " sent from it",
          path: caller.at,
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

/**
 * The MCP tools, REST operations and aggregate flows that call an operation
 * directly, each with the operation (`call`), where to report (`at`) and its
 * inputs, the inputs of the sets it lists included.
 */
function callers(document) {
  const found = [];
  const add = (node, path, inputs, label, inferred) => {
    const call = inferred !== null ? { operation: inferred, with: undefined } : callOf(node);
    if (call !== null) {
      found.push({ node, path, inputs, label, call,
        at: inferred !== null ? path : [...path, "call"] });
    }
  };
  for (const [server, path] of exposesOf(document)) {
    if (!isObject(server)) {
      continue;
    }
    const sets = setsOf(server);
    if (server.type === "mcp" && isObject(server.tools)) {
      for (const [name, tool] of Object.entries(server.tools)) {
        const inferred = isObject(tool) && needsInferredCall(tool)
          ? inferredCall(document, name) : null;
        if (direct(tool) || inferred !== null) {
          add(tool, [...path, "tools", name], inputsOf(tool, sets),
            "MCP tool '" + name + "' in '" + server.namespace + "'", inferred);
        }
      }
    } else if (server.type === "rest" && isObject(server.resources)) {
      for (const [resourceName, resource] of Object.entries(server.resources)) {
        if (!isObject(resource) || !isObject(resource.operations)) {
          continue;
        }
        for (const [name, operation] of Object.entries(resource.operations)) {
          if (direct(operation)) {
            add(operation, [...path, "resources", resourceName, "operations", name],
              [...names(server.inputParameters), ...inputsOf(resource, sets),
                ...inputsOf(operation, sets)],
              "REST operation '" + operation.method + " " + resource.path + "' in '"
                + server.namespace + "'", null);
          }
        }
      }
    }
  }
  for (const [aggregate, path] of aggregatesOf(document)) {
    if (!isObject(aggregate) || !isObject(aggregate.flows)) {
      continue;
    }
    const sets = setsOf(aggregate);
    for (const [name, flow] of Object.entries(aggregate.flows)) {
      if (direct(flow)) {
        add(flow, [...path, "flows", name], inputsOf(flow, sets),
          "aggregate '" + aggregate.namespace + "' flow '" + name + "'", null);
      }
    }
  }
  return found;
}

function exposesOf(document) {
  const exposes = [];
  if (Array.isArray(document.exposes)) {
    document.exposes.forEach((server, index) => exposes.push([server, ["exposes", index]]));
  }
  if (isObject(document.capability) && Array.isArray(document.capability.exposes)) {
    document.capability.exposes.forEach((server, index) =>
      exposes.push([server, ["capability", "exposes", index]]));
  }
  return exposes;
}

function aggregatesOf(document) {
  const aggregates = [];
  if (Array.isArray(document.aggregates)) {
    document.aggregates.forEach((aggregate, index) =>
      aggregates.push([aggregate, ["aggregates", index]]));
  }
  const own = isObject(document.capability) ? document.capability.aggregates : undefined;
  if (Array.isArray(own)) {
    own.forEach((aggregate, index) =>
      aggregates.push([aggregate, ["capability", "aggregates", index]]));
  } else if (isObject(own)) {
    for (const [key, aggregate] of Object.entries(own)) {
      aggregates.push([aggregate, ["capability", "aggregates", key]]);
    }
  }
  return aggregates;
}

/** The `inputParameterSets` of the `definitions` of an adapter or aggregate. */
function setsOf(owner) {
  return isObject(owner.definitions) && isObject(owner.definitions.inputParameterSets)
    ? owner.definitions.inputParameterSets : {};
}

/**
 * The input names of a unit as the engine expands them (`DefinitionsExpander`):
 * those of the sets it lists, then its own. An unknown set adds nothing;
 * `ikanos-definitions-references` reports it.
 */
function inputsOf(unit, sets) {
  const inputs = [];
  if (isObject(unit) && Array.isArray(unit.inputParameterSets)) {
    for (const setName of unit.inputParameterSets) {
      if (typeof setName === "string" && has(sets, setName)) {
        inputs.push(...names(sets[setName]));
      }
    }
  }
  return [...inputs, ...names(isObject(unit) ? unit.inputParameters : undefined)];
}

/**
 * Whether an MCP tool calls the consumed operation of its name, as
 * `mcp-tool-inferred-call.js` and the engine (`InferredToolCallResolver`) read
 * it: none of `call`, `steps`, `ref` or mock outputs (a map, or a list of
 * static values only).
 */
function needsInferredCall(tool) {
  if (tool.call !== undefined || tool.steps !== undefined || tool.ref !== undefined) {
    return false;
  }
  const outputs = tool.outputParameters;
  if (Array.isArray(outputs)) {
    return !(outputs.length > 0 && outputs.every((o) => isObject(o)
      && o.value !== undefined && o.mapping === undefined));
  }
  return !(isObject(outputs) && Object.keys(outputs).length > 0);
}

/**
 * The consumed operation an MCP tool without `call` calls: `namespace.name`
 * when exactly one consumed adapter has an operation (or an MCP tool) of that
 * name, or null (`ikanos-mcp-tool-inferred-call` reports the others).
 */
function inferredCall(document, name) {
  const namespaces = [];
  const consumes = [...(Array.isArray(document.consumes) ? document.consumes : []),
    ...(isObject(document.capability) && Array.isArray(document.capability.consumes)
      ? document.capability.consumes : [])];
  for (const adapter of consumes) {
    if (!isObject(adapter) || typeof adapter.namespace !== "string") {
      continue;
    }
    let found = false;
    if (adapter.type === "mcp") {
      found = entriesOf(adapter.tools).some(([toolName]) => toolName === name);
    } else if (adapter.type === "oas") {
      found = entriesOf(adapter.operations).some(([operation]) => operation === name);
    } else {
      found = entriesOf(adapter.resources).some(([, resource]) => isObject(resource)
        && entriesOf(resource.operations).some(([operation]) => operation === name));
    }
    if (found) {
      namespaces.push(adapter.namespace);
    }
  }
  return namespaces.length === 1 ? namespaces[0] + "." + name : null;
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

// ── cache ──────────────────────────────────────────────────────────────────────

/**
 * The MCP resources whose results are `cacheScope: public` (declared on the
 * resource, else on the adapter; `auto` is public unless the adapter
 * authenticates or identifies its callers) and that reach a consumed adapter
 * whose body has an `$onlyIf` on a caller claim: their content depends on the
 * caller, so the engine refuses them when the capability loads.
 */
function checkCache(document, bodies, results) {
  const claimed = new Set();
  for (const body of bodies) {
    const conditions = new Set();
    collectConditions(body.body.data, conditions);
    if ([...conditions].some((name) => CLAIM.test(name))) {
      claimed.add(headOf(body.operation));
    }
  }
  if (claimed.size === 0) {
    return;
  }
  const flows = new Map();
  for (const [aggregate] of aggregatesOf(document)) {
    if (isObject(aggregate) && typeof aggregate.namespace === "string") {
      for (const [name, flow] of entriesOf(aggregate.flows)) {
        flows.set(aggregate.namespace + "." + name, flow);
      }
    }
  }
  for (const [server, path] of exposesOf(document)) {
    if (!isObject(server) || server.type !== "mcp") {
      continue;
    }
    for (const [name, resource] of entriesOf(server.resources)) {
      if (!isObject(resource) || !isPublic(server, resource)) {
        continue;
      }
      const namespace = reached(resource, flows).find((candidate) => claimed.has(candidate));
      if (namespace !== undefined) {
        const at = [...path, "resources", Array.isArray(server.resources)
          ? server.resources.indexOf(resource) : name];
        results.push({
          message: "MCP resource '" + name + "' is cacheScope public, but it calls '" + namespace
            + "', whose body has an " + ONLY_IF + " on a caller claim (auth.claims...), so its"
            + " content depends on the caller. Declare cacheScope private",
          path: has(resource, "cacheScope") ? [...at, "cacheScope"] : at,
        });
      }
    }
  }
}

/** Whether the results of an MCP resource are `cacheScope: public`, as `CacheHints` decides. */
function isPublic(server, resource) {
  let declared = "private";
  if (resource.cacheScope !== undefined) {
    declared = resource.cacheScope;
  } else if (server.cacheScope !== undefined) {
    declared = server.cacheScope;
  }
  if (declared !== "auto") {
    return declared === "public";
  }
  const trust = isObject(server.trust) ? server.trust.mode : undefined;
  return server.authentication === undefined && (trust === undefined || trust === "none");
}

/**
 * The consumed namespaces a unit calls, through its `call` and the calls of its
 * steps, and through the aggregate flows those reach, each flow read once.
 */
function reached(unit, flows) {
  const namespaces = [];
  const pending = callTargets(unit);
  const visited = new Set();
  while (pending.length > 0) {
    const target = pending.shift();
    if (visited.has(target)) {
      continue;
    }
    visited.add(target);
    if (flows.has(target)) {
      pending.push(...callTargets(flows.get(target)));
    } else {
      namespaces.push(headOf(target));
    }
  }
  return namespaces;
}

/**
 * The operations or flows a unit's `call` and its `call` steps' `what` name,
 * nested steps included.
 */
function callTargets(unit) {
  const targets = [];
  if (!isObject(unit)) {
    return targets;
  }
  const call = callOf(unit);
  if (call !== null) {
    targets.push(call.operation);
  }
  if (typeof unit.ref === "string") {
    targets.push(unit.ref);
  }
  for (const step of allSteps(unit.steps)) {
    if (isObject(step) && step.type === "call" && typeof step.what === "string") {
      targets.push(step.what);
    }
  }
  return targets;
}

/**
 * Every step of a step list, depth first: each step, then the tracks of a
 * `parallel` step, the steps of a `sequence`, the `do` of a `forEach` and the
 * paths of a `choice`.
 */
function allSteps(collection) {
  const all = [];
  for (const [, step] of entriesOf(collection)) {
    all.push(step);
    if (isObject(step)) {
      for (const inner of ["tracks", "steps"]) {
        if (Array.isArray(step[inner])) {
          all.push(...allSteps(step[inner]));
        }
      }
      for (const body of ["do", "then", "else"]) {
        if (isObject(step[body])) {
          all.push(...allSteps([step[body]]));
        }
      }
    }
  }
  return all;
}

/** `[name, value]` entries of a map, or of a list of items named by `name`. */
function entriesOf(collection) {
  if (Array.isArray(collection)) {
    return collection.map((value, index) => [
      isObject(value) && typeof value.name === "string" ? value.name : String(index), value]);
  }
  return isObject(collection) ? Object.entries(collection) : [];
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
