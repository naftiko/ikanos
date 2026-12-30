/**
 * Polychro rule function: code-mode
 *
 * Checks the MCP adapters that turn declarative code mode on (`codeMode.mode` is `code` or
 * `hybrid`, #1467, experimental). Select the check with `functionOptions.check`:
 *
 *   - "production":    code mode in a document tagged for production: an `info.tags` entry
 *                      `production` or `prod` (any case). Code mode is meant for development
 *                      engines;
 *   - "authorization": neither `codeMode.authorization` nor the adapter's `authorization`, so
 *                      any authenticated caller of the adapter may run flows;
 *   - "hints":         a callable tool whose resolved hints (its own, else its flow's
 *                      `semantics`, else the adapter's) say neither `readOnly: true` nor
 *                      `destructive`, so every flow that calls it needs the caller's approval.
 *                      A tool with `codeMode.callable: false`, or with `codeMode.approval`
 *                      `always` or `never`, is skipped: the author decided. So is a tool code
 *                      mode never offers: app-only (`ui.visibility` without `model`), task mode
 *                      (its flow's `semantics.interaction.mode: task`), one that takes files
 *                      (a `type: file` input, its own or its flow's, `inputParameterSets`
 *                      included), or one that may ask its caller for input (an `elicit`,
 *                      `sample` or `roots` step, or a consumed MCP tool with `mayElicit: true`,
 *                      reached through its steps, its flow, a singleton `call` or `call` steps
 *                      into flows, at any depth). A tool whose `ref` names a flow of another
 *                      document is skipped when its own hints and the adapter's do not decide;
 *   - "control-authentication": no control port, a control port without `authentication`, or
 *                      one without `management.codeMode`. The engine reads the flag from the
 *                      first control port and refuses to load code mode unless that port
 *                      declares it and requires authentication. A shared
 *                      section document without `capability` is skipped: its control port is
 *                      in the capability that imports it.
 *
 * Walks MCP adapters in `capability.exposes` and in root-level `exposes`. Keyed maps and arrays
 * are both accepted.
 */
const PRODUCTION_TAGS = ["production", "prod"];

export default function codeMode(targetVal, options) {
  if (!isObject(targetVal)) {
    return;
  }
  const model = buildModel(targetVal);
  if (model.adapters.length === 0) {
    return;
  }
  const check = options && options.check;
  if (check === "production") {
    return checkProduction(targetVal, model);
  }
  if (check === "authorization") {
    return checkAuthorization(model);
  }
  if (check === "hints") {
    return checkHints(model);
  }
  if (check === "control-authentication") {
    return checkControlAuthentication(targetVal, model);
  }
  return;
}

function buildModel(doc) {
  const capability = isObject(doc.capability) ? doc.capability : {};
  const sections = (name) => [
    { list: doc[name], base: [name] },
    { list: capability[name], base: ["capability", name] },
  ];

  const adapters = []; // MCP adapters with code mode on, with their path
  const controls = []; // control adapters, in document order
  for (const { list, base } of sections("exposes")) {
    for (const [key, adapter] of entries(list)) {
      if (!isObject(adapter)) {
        continue;
      }
      if (adapter.type === "mcp" && isOn(adapter.codeMode)) {
        adapters.push({ adapter, path: [...base, key], name: adapterName(adapter, key) });
      } else if (adapter.type === "control") {
        controls.push({ adapter, path: [...base, key] });
      }
    }
  }

  const flows = new Map(); // "ns.flow" -> flow
  const flowSets = new Map(); // flow -> the inputParameterSets of its aggregate's definitions
  for (const { list } of sections("aggregates")) {
    for (const [, aggregate] of entries(list)) {
      if (!isObject(aggregate) || typeof aggregate.namespace !== "string") {
        continue;
      }
      for (const [flowKey, flow] of entries(aggregate.flows)) {
        if (isObject(flow)) {
          flows.set(aggregate.namespace + "." + flowKey, flow);
          flowSets.set(flow, inputParameterSets(aggregate));
        }
      }
    }
  }

  const elicitingTools = new Set(); // "ns.tool" of consumed MCP tools with mayElicit: true
  for (const { list } of sections("consumes")) {
    for (const [, client] of entries(list)) {
      if (!isObject(client) || client.type !== "mcp" || typeof client.namespace !== "string") {
        continue;
      }
      for (const [toolKey, tool] of entries(client.tools)) {
        if (isObject(tool) && tool.mayElicit === true) {
          elicitingTools.add(client.namespace + "." + toolKey);
        }
      }
    }
  }
  return { adapters, controls, flows, flowSets, elicitingTools };
}

// ── production ───────────────────────────────────────────────────────

function checkProduction(doc, model) {
  const tags = isObject(doc.info) && Array.isArray(doc.info.tags) ? doc.info.tags : [];
  const tag = tags.find((t) => typeof t === "string"
    && PRODUCTION_TAGS.includes(t.trim().toLowerCase()));
  if (tag === undefined) {
    return [];
  }
  return model.adapters.map(({ adapter, path, name }) => ({
    message: "MCP adapter '" + name + "' turns code mode on (" + adapter.codeMode.mode + ")"
      + " in a document tagged '" + tag + "'. Code mode is experimental and meant for"
      + " development engines: agents run flows they write over its tools. Set"
      + " codeMode.mode: off, or remove the tag if this capability does not run in"
      + " production.",
    path: [...path, "codeMode", "mode"],
  }));
}

// ── authorization ────────────────────────────────────────────────────

function checkAuthorization(model) {
  const results = [];
  for (const { adapter, path, name } of model.adapters) {
    if (isObject(adapter.codeMode.authorization) || isObject(adapter.authorization)) {
      continue;
    }
    results.push({
      message: "MCP adapter '" + name + "' turns code mode on without codeMode.authorization"
        + " (nor an adapter authorization), so any authenticated caller may run flows over"
        + " its tools. Declare codeMode.authorization: scopes or claims to restrict it, or"
        + " access: authenticated to allow every authenticated caller explicitly.",
      path: [...path, "codeMode"],
    });
  }
  return results;
}

// ── hints ────────────────────────────────────────────────────────────

function checkHints(model) {
  const results = [];
  for (const { adapter, path, name } of model.adapters) {
    for (const [toolKey, tool] of entries(adapter.tools)) {
      if (!isObject(tool)) {
        continue;
      }
      const toolCodeMode = isObject(tool.codeMode) ? tool.codeMode : {};
      if (toolCodeMode.callable === false
        || toolCodeMode.approval === "always" || toolCodeMode.approval === "never") {
        continue;
      }
      const flow = typeof tool.ref === "string" ? model.flows.get(tool.ref) : undefined;
      if (neverOffered(tool, flow, adapter, model)) {
        continue;
      }
      const readOnly = resolvedHint(tool, flow, adapter, "readOnly");
      const destructive = resolvedHint(tool, flow, adapter, "destructive");
      if (readOnly === true || typeof destructive === "boolean") {
        continue;
      }
      if (typeof tool.ref === "string" && flow === undefined) {
        continue; // a flow of another document: its semantics are out of reach
      }
      const toolName = typeof tool.name === "string" ? tool.name : String(toolKey);
      results.push({
        message: "MCP tool '" + toolName + "' of code mode adapter '" + name + "' says neither"
          + " readOnly: true nor destructive in its hints (its own, its flow's semantics or"
          + " the adapter's), so every submitted flow that calls it needs the caller's"
          + " approval. Declare hints.readOnly: true, or hints.destructive: false or true;"
          + " or set codeMode.approval to always or never.",
        path: [...path, "tools", toolKey],
      });
    }
  }
  return results;
}

/**
 * Whether code mode leaves the tool out (McpServerAdapter.codeModeEndpoint), as far as this
 * document shows: app-only, task mode, takes files (McpServerAdapter.fileTools), or may ask its
 * caller for input (Elicitation.modes).
 */
function neverOffered(tool, flow, adapter, model) {
  const ui = isObject(tool.ui) ? tool.ui : {};
  if (Array.isArray(ui.visibility) && ui.visibility.length > 0
    && !ui.visibility.includes("model")) {
    return true;
  }
  const interaction = flow && isObject(flow.semantics) ? flow.semantics.interaction : undefined;
  if (isObject(interaction) && interaction.mode === "task") {
    return true;
  }
  if (takesFiles(tool, inputParameterSets(adapter))
    || (flow !== undefined && takesFiles(flow, model.flowSets.get(flow)))) {
    return true;
  }
  const seen = new Set();
  if (typeof tool.ref === "string") {
    return flowAsks(flow, model, seen);
  }
  return callAsks(tool.call, model, seen) || stepsAsk(tool.steps, model, seen);
}

/**
 * Whether a tool or flow takes a file: a `type: file` input among its inputs as the engine
 * expands them (DefinitionsExpander): the entries of its `inputParameterSets`, from `sets`,
 * then its own `inputParameters`, an own entry replacing a set's entry of the same name.
 */
function takesFiles(unit, sets) {
  const inputs = new Map();
  const names = Array.isArray(unit.inputParameterSets) ? unit.inputParameterSets
    : typeof unit.inputParameterSets === "string" ? [unit.inputParameterSets] : [];
  for (const setName of names) {
    const set = typeof setName === "string" && Object.prototype.hasOwnProperty.call(sets, setName)
      ? sets[setName] : undefined;
    for (const [key, input] of entries(set)) {
      inputs.set(inputName(key, input), input);
    }
  }
  for (const [key, input] of entries(unit.inputParameters)) {
    inputs.set(inputName(key, input), input);
  }
  return [...inputs.values()].some((input) => isObject(input) && input.type === "file");
}

function inputName(key, input) {
  return isObject(input) && typeof input.name === "string" ? input.name : String(key);
}

/** The `definitions.inputParameterSets` of an adapter or aggregate, or an empty object. */
function inputParameterSets(owner) {
  return isObject(owner.definitions) && isObject(owner.definitions.inputParameterSets)
    ? owner.definitions.inputParameterSets : {};
}

const ASKING_STEPS = ["elicit", "sample", "roots"];

/** Whether a flow of this document asks: its singleton `call`, or its steps. Each flow once. */
function flowAsks(flow, model, seen) {
  if (!isObject(flow) || seen.has(flow)) {
    return false;
  }
  seen.add(flow);
  return callAsks(flow.call, model, seen) || stepsAsk(flow.steps, model, seen);
}

/** A singleton `call`: a string, or an object with `operation`. */
function callAsks(call, model, seen) {
  const target = typeof call === "string" ? call
    : isObject(call) && typeof call.operation === "string" ? call.operation : undefined;
  return target !== undefined && targetAsks(target, model, seen);
}

/** A call target: a consumed MCP tool with `mayElicit: true`, or a flow that asks. */
function targetAsks(target, model, seen) {
  return model.elicitingTools.has(target) || flowAsks(model.flows.get(target), model, seen);
}

/** Steps, nested ones included: one that asks, or a `call` step into a target that asks. */
function stepsAsk(node, model, seen) {
  if (Array.isArray(node)) {
    return node.some((child) => stepsAsk(child, model, seen));
  }
  if (!isObject(node)) {
    return false;
  }
  if (ASKING_STEPS.includes(node.type)) {
    return true;
  }
  if (node.type === "call" && typeof node.what === "string"
    && targetAsks(node.what, model, seen)) {
    return true;
  }
  return Object.values(node).some((child) => stepsAsk(child, model, seen));
}

/**
 * A hint of a tool as the engine resolves it: its own, else derived from its flow's semantics
 * (`safe: true` gives readOnly: true and destructive: false, `safe: false` gives readOnly:
 * false), else the adapter's hints. A tool that declares destructive: true without its own
 * readOnly resolves readOnly to false (McpToolHintsSpec.merge).
 */
function resolvedHint(tool, flow, adapter, hint) {
  const own = isObject(tool.hints) ? tool.hints : {};
  if (typeof own[hint] === "boolean") {
    return own[hint];
  }
  if (hint === "readOnly" && own.destructive === true) {
    return false;
  }
  const safe = flow && isObject(flow.semantics) ? flow.semantics.safe : undefined;
  if (hint === "readOnly" && typeof safe === "boolean") {
    return safe;
  }
  if (hint === "destructive" && safe === true) {
    return false;
  }
  const base = isObject(adapter.hints) ? adapter.hints[hint] : undefined;
  return typeof base === "boolean" ? base : undefined;
}

// ── control port authentication ──────────────────────────────────────

function checkControlAuthentication(doc, model) {
  const control = model.controls[0];
  if (!control) {
    if (!isObject(doc.capability)) {
      return []; // a shared section document: the importing capability has the control port
    }
    return model.adapters.map(({ path, name }) => ({
      message: "MCP adapter '" + name + "' turns code mode on, but the capability has no"
        + " control port. Code mode needs a control port with authentication and"
        + " management.codeMode, which turns it on and off: the engine refuses to load"
        + " otherwise.",
      path: [...path, "codeMode", "mode"],
    }));
  }
  const auth = control.adapter.authentication;
  if (isObject(auth) && typeof auth.type === "string") {
    const management = isObject(control.adapter.management) ? control.adapter.management : {};
    if (isObject(management.codeMode)) {
      return [];
    }
    return [{
      message: "The control port declares no management.codeMode, but code mode is on for MCP"
        + " adapter" + (model.adapters.length > 1 ? "s " : " ")
        + model.adapters.map(({ name }) => "'" + name + "'").join(", ")
        + ". The flag it declares turns code mode on and off: the engine refuses to load code"
        + " mode without it. Declare management.codeMode on the control port.",
      path: control.path,
    }];
  }
  return [{
    message: "The control port has no authentication, but code mode is on for MCP adapter"
      + (model.adapters.length > 1 ? "s " : " ")
      + model.adapters.map(({ name }) => "'" + name + "'").join(", ")
      + ". Its management.codeMode turns code mode on and off, so the engine refuses to load"
      + " code mode unless the control port requires authentication. Declare authentication"
      + " on the control port.",
    path: control.path,
  }];
}

// ── helpers ──────────────────────────────────────────────────────────

function isOn(block) {
  return isObject(block) && (block.mode === "code" || block.mode === "hybrid");
}

function adapterName(adapter, key) {
  return typeof adapter.namespace === "string" ? adapter.namespace : String(key);
}

function entries(collection) {
  if (Array.isArray(collection)) {
    return collection.map((value, i) => [i, value]);
  }
  if (isObject(collection)) {
    return Object.entries(collection);
  }
  return [];
}

function isObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}
