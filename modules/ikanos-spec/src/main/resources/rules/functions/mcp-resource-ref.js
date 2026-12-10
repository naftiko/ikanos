/**
 * Polychro rule function: mcp-resource-ref
 *
 * Enforces `ikanos-mcp-resource-ref`: the checks the engine makes at load on an exposed MCP
 * resource that declares `ref` to an aggregate flow (AggregateRefResolver.resolveMcpResourceRef),
 * so that a capability that lints clean also starts:
 *
 *   - the flow must not run as a task (`semantics.interaction.mode: task`): a read cannot
 *     become one;
 *   - each `{variable}` of the resource URI must be an input of the flow, or be read by the
 *     resource's `with` (`{{variable}}`, or `<adapter namespace>.<variable>`);
 *   - a variable passed to an input, directly or through `with`, must reach a scalar input
 *     (string, number, integer or boolean; a `file` input and any other type are not);
 *   - each required input of the flow that has no default must be a variable of the URI or be
 *     set by `with`.
 *
 * `semantics.safe: false` is reported by `ikanos-aggregate-semantics-consistency`.
 *
 * The inputs of a flow are read as the engine expands them (DefinitionsExpander): those of the
 * `inputParameterSets` the flow lists, in order, from the `definitions` of its aggregate, then its
 * own `inputParameters`, an own entry replacing a set's entry of the same name whole. An input
 * with `schema: name` takes the type (and the default) of that schema of the aggregate's
 * `definitions`, and `required` and `description` from its own use. An input without a type is a
 * string. A flow that cannot be found, or an unknown set or schema, is left to the other rules
 * (`ikanos-definitions-references` reports the unknown ones).
 *
 * Walks both `capability.exposes` and root-level `exposes` and `aggregates` (shared section
 * documents).
 */
const TEMPLATE_VARIABLE = /\{([a-zA-Z0-9_]+)\}/g;
const SCALARS = new Set(["string", "number", "integer", "boolean"]);

export default function mcpResourceRef(targetVal) {
  if (!isObject(targetVal)) {
    return;
  }
  const results = [];
  scan(targetVal, [], results);
  if (isObject(targetVal.capability)) {
    scan(targetVal.capability, ["capability"], results);
  }
  return results;
}

function scan(root, basePath, results) {
  if (!Array.isArray(root.exposes)) {
    return;
  }
  const flows = flowIndex(root.aggregates);
  root.exposes.forEach((adapter, index) => {
    if (!isObject(adapter) || adapter.type !== "mcp" || !isObject(adapter.resources)) {
      return;
    }
    for (const [name, resource] of Object.entries(adapter.resources)) {
      if (!isObject(resource) || typeof resource.ref !== "string") {
        continue;
      }
      const flow = flows.get(resource.ref);
      if (flow) {
        checkResource(adapter, name, resource, flow,
          [...basePath, "exposes", index, "resources", name], results);
      }
    }
  });
}

function checkResource(adapter, name, resource, flow, path, results) {
  const label = "MCP resource '" + name + "' uses 'ref: " + resource.ref + "'";
  const fail = (message, key) => results.push({
    message: label + ", " + message,
    path: key ? [...path, key] : path,
  });

  const interaction = isObject(flow.unit.semantics) ? flow.unit.semantics.interaction : null;
  if (isObject(interaction) && interaction.mode === "task") {
    fail("a flow that runs as a task (semantics.interaction.mode: task). A resource read cannot"
      + " run as a task: expose the flow as a tool instead.", "ref");
  }

  const inputs = expandedInputs(flow);
  const variables = templateVariables(resource.uri);
  const withValues = isObject(resource.with) ? resource.with : {};
  const namespace = typeof adapter.namespace === "string" ? adapter.namespace : null;

  for (const variable of variables) {
    const input = inputs.get(variable);
    if (!input) {
      if (!Object.values(withValues).some((v) => readsVariable(variable, v, namespace))) {
        fail("but flow '" + resource.ref + "' has no input '" + variable + "' and the resource's"
          + " 'with' does not use '{" + variable + "}'. A variable is passed as the flow input of"
          + " the same name, or through 'with' ({{" + variable + "}}): rename it, add the input to"
          + " the flow, or map it in 'with'.", "uri");
      }
    } else if (!isScalar(input)) {
      fail("but '{" + variable + "}' goes to input '" + variable + "' of flow '" + resource.ref
        + "', which is not a string, number, integer or boolean. A URI segment can only carry a"
        + " scalar.", "uri");
    }
  }
  for (const [key, value] of Object.entries(withValues)) {
    const input = inputs.get(key);
    if (!input || isScalar(input) || typeof value !== "string") {
      continue;
    }
    for (const variable of variables) {
      if (readsVariable(variable, value, namespace)) {
        fail("but 'with' passes '{" + variable + "}' to input '" + key + "' of flow '"
          + resource.ref + "', which is not a string, number, integer or boolean. A URI segment"
          + " can only carry a scalar.", "with");
      }
    }
  }
  for (const [inputName, input] of inputs) {
    if (input.required === true && input.default === undefined
      && !variables.includes(inputName) && !Object.hasOwn(withValues, inputName)) {
      fail("whose input '" + inputName + "' is required, but the resource URI has no '{"
        + inputName + "}' variable and its 'with' does not set it.", "uri");
    }
  }
}

/** The `{name}` variables of a URI, as the engine reads them. */
function templateVariables(uri) {
  const names = [];
  if (typeof uri === "string") {
    for (const match of uri.matchAll(TEMPLATE_VARIABLE)) {
      if (!names.includes(match[1])) {
        names.push(match[1]);
      }
    }
  }
  return names;
}

function readsVariable(variable, value, namespace) {
  if (typeof value !== "string") {
    return false;
  }
  if (namespace !== null && value === namespace + "." + variable) {
    return true;
  }
  // `variable` comes from TEMPLATE_VARIABLE (`[a-zA-Z0-9_]+`), so it holds no regex metacharacter.
  // nosemgrep: javascript.lang.security.audit.detect-non-literal-regexp.detect-non-literal-regexp
  return new RegExp("\\{\\{\\s*" + variable + "\\s*\\}\\}").test(value);
}

/** An input without a declared type is a string; a `file` input is not a scalar. */
function isScalar(input) {
  return input.type === undefined || (typeof input.type === "string"
    && SCALARS.has(input.type.toLowerCase()));
}

/** `"namespace.flow"` to `{ unit, aggregate }`, over the aggregates (a list, or a map). */
function flowIndex(aggregates) {
  const index = new Map();
  const list = Array.isArray(aggregates) ? aggregates
    : isObject(aggregates) ? Object.values(aggregates) : [];
  for (const aggregate of list) {
    if (!isObject(aggregate) || typeof aggregate.namespace !== "string") {
      continue;
    }
    const flows = isObject(aggregate.flows) ? aggregate.flows : {};
    for (const [name, unit] of Object.entries(flows)) {
      if (isObject(unit)) {
        index.set(aggregate.namespace + "." + name, { unit, aggregate });
      }
    }
  }
  return index;
}

/**
 * The inputs of a flow as DefinitionsExpander leaves them, by name:
 * `{ type, required, default }` each. The sets, then the flow's own inputs, which replace.
 */
function expandedInputs(flow) {
  const definitions = isObject(flow.aggregate.definitions) ? flow.aggregate.definitions : {};
  const sets = isObject(definitions.inputParameterSets) ? definitions.inputParameterSets : {};
  const schemas = isObject(definitions.schemas) ? definitions.schemas : {};
  const own = named(flow.unit.inputParameters);
  const inputs = new Map();
  const setNames = Array.isArray(flow.unit.inputParameterSets) ? flow.unit.inputParameterSets : [];
  for (const setName of setNames) {
    if (typeof setName === "string" && Object.hasOwn(sets, setName)) {
      for (const [inputName, param] of named(sets[setName])) {
        if (!own.some(([ownName]) => ownName === inputName)) {
          inputs.set(inputName, resolve(param, schemas));
        }
      }
    }
  }
  for (const [inputName, param] of own) {
    inputs.set(inputName, resolve(param, schemas));
  }
  return inputs;
}

/** `[name, input]` pairs of a map keyed by name, or of a list of inputs with a `name`. */
function named(collection) {
  if (Array.isArray(collection)) {
    return collection
      .filter((param) => isObject(param) && typeof param.name === "string")
      .map((param) => [param.name, param]);
  }
  return isObject(collection)
    ? Object.entries(collection).filter(([, param]) => isObject(param)) : [];
}

/**
 * The type, `required` and default of an input once its `schema:` is expanded: the schema's type,
 * the use's `required`, the use's default or else the schema's. A chain of schemas is followed
 * once per name.
 */
function resolve(param, schemas) {
  let type = param.type;
  let fallbackDefault;
  const seen = new Set();
  let current = param;
  while (isObject(current) && typeof current.schema === "string" && !seen.has(current.schema)) {
    seen.add(current.schema);
    current = Object.hasOwn(schemas, current.schema) ? schemas[current.schema] : null;
    if (isObject(current)) {
      type = current.type !== undefined ? current.type : type;
      if (fallbackDefault === undefined) {
        fallbackDefault = current.default;
      }
    }
  }
  return {
    type: type,
    required: param.required === true,
    default: param.default !== undefined ? param.default : fallbackDefault,
  };
}

function isObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}
