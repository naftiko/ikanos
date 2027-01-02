/**
 * Spectral custom function: output-mappings
 *
 * The load checks of the engine's OutputMappingValidator and JsonPathInputs (#1104) on the
 * output mappings a capability writes inline. Of an output bound with `schema:`, only the
 * placeholders of its `mapping` and of the mappings it binds the schema with (its `mappings`
 * merged over the mapping sets it lists, #1133) are checked here: the `definitions` function
 * checks its shape. A mapping that does not compile is left to the engine, which
 * reads it with Jayway.
 *
 * check: placement (errors)
 *   - a `{{` that opens no input placeholder;
 *   - a placeholder outside a filter, inside a list literal the author wrote, or where a
 *     property name goes;
 *   - a placeholder in the output of a consumed operation, which has no caller;
 *   - `select` or a placeholder on an output object with properties, or on object items, which
 *     the runtime reads from the root or from each element, never through their mapping;
 *   - `select: first`, `last` or `single` on an array output whose mapping ends with a filter or
 *     a wildcard.
 *
 * check: inputs (warnings)
 *   - a placeholder that names no input the MCP tool, MCP resource, REST operation or aggregate
 *     flow declares (in a call step's output, #1463, nor a step of the unit; in an MCP prompt's
 *     step output, no argument of the prompt nor a step);
 *   - a `{{name}}` inside a quoted string or a regular expression, which stays literal text.
 *
 * In an exposed output, `value` is a static value, never a mapping: only `mapping` is read. In a
 * consumed output, `value` is the JSONPath.
 */
export default function outputMappings(targetVal, options) {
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
  const check = options && options.check;
  const results = [];
  const report = (kind, message, path) => {
    if (kind === check) {
      results.push({ message, path });
    }
  };

  for (const c of entries(capability.consumes)) {
    const consumed = c.value;
    if (consumed && consumed.type === "oas") {
      // A consumed OpenAPI adapter keeps its operations at the top level (#1417)
      for (const o of entries(consumed.operations)) {
        const location = "Consumed adapter '" + consumed.namespace + "', operation '" + o.key
          + "'";
        const base = ["capability", "consumes"].concat(c.locator, "operations", o.locator,
          "outputParameters");
        for (const out of entries(o.value && o.value.outputParameters)) {
          walkConsumed(out.value, location, base.concat(out.locator), report);
        }
      }
      continue;
    }
    if (!consumed || consumed.type !== "http") {
      continue;
    }
    for (const r of entries(consumed.resources)) {
      for (const o of entries(r.value && r.value.operations)) {
        const location = "Consumed adapter '" + consumed.namespace + "', operation '" + o.key
          + "'";
        const base = ["capability", "consumes"].concat(c.locator, "resources", r.locator,
          "operations", o.locator, "outputParameters");
        for (const out of entries(o.value && o.value.outputParameters)) {
          walkConsumed(out.value, location, base.concat(out.locator), report);
        }
      }
    }
  }

  for (const e of entries(capability.exposes)) {
    const server = e.value;
    if (!server || typeof server !== "object") {
      continue;
    }
    const serverPath = ["capability", "exposes"].concat(e.locator);
    const sets = mappingSets(server);
    if (server.type === "mcp") {
      const adapter = "MCP adapter '" + server.namespace + "'";
      for (const t of entries(server.tools)) {
        const tool = t.value || {};
        const inputs = names(tool.inputParameters);
        // A ref tool that declares no inputs of its own takes the flow's
        const checkNames = tool.ref === undefined || inputs.size > 0;
        addKeys(inputs, tool.with);
        outputs(tool.outputParameters, adapter + ", tool '" + t.key + "'",
          serverPath.concat("tools", t.locator, "outputParameters"), inputs, checkNames,
          sets, report);
        stepOutputs(tool, adapter + ", tool '" + t.key + "'",
          serverPath.concat("tools", t.locator), inputs, checkNames, sets, report);
      }
      for (const r of entries(server.resources)) {
        const resource = r.value || {};
        const inputs = new Set();
        if (typeof resource.uri === "string") {
          for (const match of resource.uri.matchAll(/\{([^{}]+)\}/g)) {
            inputs.add(match[1].trim());
          }
        }
        addKeys(inputs, resource.with);
        outputs(resource.outputParameters, adapter + ", resource '" + r.key + "'",
          serverPath.concat("resources", r.locator, "outputParameters"), inputs, true, sets,
          report);
        stepOutputs(resource, adapter + ", resource '" + r.key + "'",
          serverPath.concat("resources", r.locator), inputs, true, sets, report);
      }
      for (const p of entries(server.prompts)) {
        // A prompt's step outputs read its arguments (#1463)
        const prompt = p.value || {};
        stepOutputs(prompt, adapter + ", prompt '" + p.key + "'",
          serverPath.concat("prompts", p.locator), names(prompt.arguments), true, sets, report);
      }
    } else if (server.type === "rest") {
      const adapter = "REST adapter '" + server.namespace + "'";
      for (const r of entries(server.resources)) {
        const resource = r.value || {};
        for (const o of entries(resource.operations)) {
          const operation = o.value || {};
          const inputs = names(resource.inputParameters);
          for (const name of names(operation.inputParameters)) {
            inputs.add(name);
          }
          const checkNames = operation.ref === undefined || inputs.size > 0;
          addKeys(inputs, operation.with);
          outputs(operation.outputParameters, adapter + ", operation '" + o.key + "'",
            serverPath.concat("resources", r.locator, "operations", o.locator,
              "outputParameters"), inputs, checkNames, sets, report);
          stepOutputs(operation, adapter + ", operation '" + o.key + "'",
            serverPath.concat("resources", r.locator, "operations", o.locator), inputs,
            checkNames, sets, report);
        }
      }
    }
  }

  for (const a of entries(capability.aggregates)) {
    const aggregate = a.value || {};
    const sets = mappingSets(aggregate);
    for (const f of entries(aggregate.flows)) {
      const flow = f.value || {};
      const inputs = names(flow.inputParameters);
      addKeys(inputs, flow.with);
      outputs(flow.outputParameters, "Aggregate '" + aggregate.namespace + "', flow '" + f.key
        + "'", ["capability", "aggregates"].concat(a.locator, "flows", f.locator,
        "outputParameters"), inputs, true, sets, report);
      stepOutputs(flow, "Aggregate '" + aggregate.namespace + "', flow '" + f.key + "'",
        ["capability", "aggregates"].concat(a.locator, "flows", f.locator), inputs, true, sets,
        report);
    }
  }
  return results;
}

function walkConsumed(output, location, path, report) {
  if (!output || typeof output !== "object") {
    return;
  }
  for (const key of ["value", "mapping"]) {
    const mapping = output[key];
    if (hasPlaceholders(mapping)) {
      report("placement", location + ": mapping '" + mapping + "' reads an input, which only"
        + " the outputs of an MCP tool, MCP resource, REST operation or aggregate flow can do.",
        path.concat(key));
    }
  }
  for (const child of children(output, path)) {
    walkConsumed(child.value, location, child.path, report);
  }
}

/**
 * The steps of a step list, at any depth (sequence steps, choice paths, forEach bodies and
 * parallel tracks), each with its path in the document.
 */
function allSteps(steps, path) {
  const found = [];
  const visit = (step, at) => {
    if (!step || typeof step !== "object" || Array.isArray(step)) {
      return;
    }
    found.push({ step, path: at });
    if (step.type === "sequence" && Array.isArray(step.steps)) {
      step.steps.forEach((inner, index) => visit(inner, at.concat("steps", index)));
    } else if (step.type === "choice") {
      ["then", "else"].forEach((key) => visit(step[key], at.concat(key)));
    } else if (step.type === "forEach") {
      visit(step.do, at.concat("do"));
    } else if (step.type === "parallel" && Array.isArray(step.tracks)) {
      step.tracks.forEach((track, index) => visit(track, at.concat("tracks", index)));
    }
  };
  if (Array.isArray(steps)) {
    steps.forEach((step, index) => visit(step, path.concat(index)));
  }
  return found;
}

/**
 * Check the outputs of the call steps of a unit, at any depth (#1463), as the unit's own: their
 * filters may read the unit's inputs and the outputs of its steps, by step name.
 */
function stepOutputs(unit, location, unitPath, inputs, checkNames, sets, report) {
  const steps = allSteps(unit.steps, unitPath.concat("steps"));
  const known = new Set(inputs);
  for (const s of steps) {
    if (typeof s.step.name === "string") {
      known.add(s.step.name);
    }
  }
  for (const s of steps) {
    if (s.step.type === "call") {
      outputs(s.step.outputParameters, location + ", step '" + s.step.name + "'",
        s.path.concat("outputParameters"), known, checkNames, sets, report);
    }
  }
}

function outputs(list, location, path, inputs, checkNames, sets, report) {
  for (const out of entries(list)) {
    walkExposed(out.value, location, path.concat(out.locator), inputs, checkNames, sets, true,
      report);
  }
}

/**
 * @param readFromRoot whether an object with properties here is read from the response root or
 *     from each element, never through its mapping: an output and array items
 */
function walkExposed(output, location, path, inputs, checkNames, sets, readFromRoot,
    report) {
  if (!output || typeof output !== "object") {
    return;
  }
  if (output.schema !== undefined) {
    // Its shape is checked by the definitions function; its placeholders are checked here
    placeholders(typeof output.mapping === "string" ? output.mapping : null, location,
      path.concat("mapping"), inputs, checkNames, report);
    const bound = boundMappings(output, path, sets);
    for (const key of Object.keys(bound)) {
      placeholders(bound[key].value, location, bound[key].at, inputs, checkNames, report);
    }
    return;
  }
  const mapping = typeof output.mapping === "string" ? output.mapping : null;
  const type = typeof output.type === "string" ? output.type.toLowerCase() : null;
  if (readFromRoot && type === "object" && hasProperties(output)
      && (output.select !== undefined || hasPlaceholders(mapping))) {
    report("placement", location + ": an output object with properties, or object items, is"
      + " read from the response root or from each element, never through its mapping, so its"
      + " 'select' and input placeholders have no effect. Move the object under a property,"
      + " whose mapping selects it, or drop its properties to return the selected object as it"
      + " is.", path.concat(output.select !== undefined ? "select" : "mapping"));
  }
  if (type === "array" && ["first", "last", "single"].includes(output.select)
      && endsWithElementSelector(mapping)) {
    report("placement", location + ": 'select: " + output.select + "' on an array output keeps"
      + " one match of mapping '" + mapping + "', which ends with a filter or a wildcard: its"
      + " matches are the list's elements, not lists, so the output is always null. Use"
      + " 'select: all' for the list of matches, or type object or a scalar type for one"
      + " element.", path.concat("select"));
  }
  placeholders(mapping, location, path.concat("mapping"), inputs, checkNames, report);
  if (output.items && typeof output.items === "object" && !Array.isArray(output.items)) {
    walkExposed(output.items, location, path.concat("items"), inputs, checkNames, sets, true,
      report);
  }
  if (output.values && typeof output.values === "object") {
    walkExposed(output.values, location, path.concat("values"), inputs, checkNames, sets,
      false, report);
  }
  for (const p of entries(output.properties)) {
    walkExposed(p.value, location, path.concat("properties", p.locator), inputs, checkNames,
      sets, false, report);
  }
}

/** The mapping sets an adapter or an aggregate declares in its definitions, by name. */
function mappingSets(owner) {
  const sets = Object.create(null);
  const defs = owner && typeof owner.definitions === "object" ? owner.definitions : null;
  const declared = defs && defs.mappingSets;
  if (declared && typeof declared === "object" && !Array.isArray(declared)) {
    for (const name of Object.keys(declared)) {
      sets[name] = declared[name];
    }
  }
  return sets;
}

/**
 * The mappings that bind the schema of an output, as the engine merges them before it checks
 * them (#1133): the mapping sets it lists by path, in order, a later set winning, then its own
 * `mappings`, which win last. Each value comes with the path a finding points at: the entry of
 * `mappings`, or the name of the set it comes from. An unknown set is left to the definitions
 * function.
 */
function boundMappings(output, path, sets) {
  const bound = Object.create(null);
  const listed = output.mappingSets;
  const names = listed === undefined || listed === null ? []
    : Array.isArray(listed) ? listed : [listed];
  names.forEach((name, index) => {
    const key = name === null || typeof name !== "object" ? String(name) : null;
    const set = key !== null && Object.prototype.hasOwnProperty.call(sets, key) ? sets[key]
      : null;
    if (!set || typeof set !== "object" || Array.isArray(set)) {
      return;
    }
    const at = Array.isArray(listed) ? path.concat("mappingSets", index)
      : path.concat("mappingSets");
    for (const entry of Object.keys(set)) {
      bound[entry] = { value: typeof set[entry] === "string" ? set[entry] : null, at };
    }
  });
  if (output.mappings && typeof output.mappings === "object") {
    for (const entry of Object.keys(output.mappings)) {
      const value = output.mappings[entry];
      bound[entry] = { value: typeof value === "string" ? value : null,
        at: path.concat("mappings", entry) };
    }
  }
  return bound;
}

/** The placeholder errors and warnings of one mapping, as JsonPathInputs and the validator. */
function placeholders(mapping, location, at, inputs, checkNames, report) {
  if (!hasPlaceholders(mapping)) {
    return;
  }
  const scanned = scan(mapping);
  for (const name of scanned.quoted) {
    report("inputs", location + ": {{" + name + "}} in mapping '" + mapping + "' is inside a"
      + " quoted string or a regular expression, so it is literal text. To read the input,"
      + " write it without quotes: the engine inserts it as a quoted literal.", at);
  }
  let misplaced = scanned.stray > 0;
  if (scanned.stray > 0) {
    report("placement", location + ": mapping '" + mapping + "' has a '{{' that opens no"
      + " input placeholder. Write an input as {{name}}, inside a filter.", at);
  }
  for (const p of scanned.placeholders) {
    if (!p.inFilter) {
      misplaced = true;
      report("placement", location + ": placeholder {{" + p.name + "}} in mapping '" + mapping
        + "' is outside a filter. An input can only be compared in a filter, such as"
        + " [?(@.number == {{" + p.name + "}})].", at);
    } else if (p.inList) {
      misplaced = true;
      report("placement", location + ": placeholder {{" + p.name + "}} in mapping '" + mapping
        + "' is inside a list. Pass the whole list as one input, such as [?(@.status in {{"
        + p.name + "}})]: the engine writes each of its values as a literal.", at);
    } else if (p.inProperty) {
      misplaced = true;
      report("placement", location + ": placeholder {{" + p.name + "}} in mapping '" + mapping
        + "' is where a property name goes. An input can only be a value compared in a"
        + " filter, such as [?(@.number == {{" + p.name + "}})].", at);
    }
  }
  if (!misplaced && checkNames) {
    for (const p of scanned.placeholders) {
      if (!declared(p.name, inputs)) {
        report("inputs", location + ": placeholder {{" + p.name + "}} in mapping '" + mapping
          + "' names no declared input, so it reads null unless one is passed.", at);
      }
    }
  }
}

function children(output, path) {
  const found = [];
  if (output.items && typeof output.items === "object") {
    if (Array.isArray(output.items)) {
      output.items.forEach((value, index) => found.push({ value, path: path.concat("items",
        index) }));
    } else {
      found.push({ value: output.items, path: path.concat("items") });
    }
  }
  if (output.values && typeof output.values === "object") {
    found.push({ value: output.values, path: path.concat("values") });
  }
  for (const p of entries(output.properties)) {
    found.push({ value: p.value, path: path.concat("properties", p.locator) });
  }
  return found;
}

function hasProperties(output) {
  return entries(output.properties).length > 0;
}

function declared(name, inputs) {
  if (inputs.has(name) || name.startsWith("auth.")) {
    return true;
  }
  const dot = name.indexOf(".");
  return dot > 0 && inputs.has(name.substring(0, dot));
}

function names(parameters) {
  const found = new Set();
  for (const p of entries(parameters)) {
    found.add(p.key);
  }
  return found;
}

function addKeys(set, map) {
  if (map && typeof map === "object" && !Array.isArray(map)) {
    for (const key of Object.keys(map)) {
      set.add(key);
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

// --- As the engine's JsonPathInputs -------------------------------------------------------

const PLACEHOLDER = /\{\{\s*([A-Za-z_][A-Za-z0-9_\-]*(?:\.[A-Za-z0-9_\-]+)*)\s*\}\}/y;
const FILTER_OPEN = /\[\s*\?\s*\(/y;

function hasPlaceholders(mapping) {
  return typeof mapping === "string" && mapping.includes("{{");
}

function lookingAt(regex, text, index) {
  regex.lastIndex = index;
  return regex.exec(text);
}

/** Placeholders, quoted names and stray openings, tracking filters, quotes and regexes. */
function scan(mapping) {
  const placeholders = [];
  const quoted = [];
  let stray = 0;
  const filters = []; // paren depth of each open filter, innermost last
  const brackets = []; // in a filter: true for a list literal, false for a path
  let quote = null;
  for (let i = 0; i < mapping.length; i++) {
    const c = mapping[i];
    if (quote !== null) {
      if (c === "\\") {
        i++;
      } else if (c === quote) {
        quote = null;
      } else if (mapping.startsWith("{{", i)) {
        const m = lookingAt(PLACEHOLDER, mapping, i);
        if (m) {
          quoted.push(m[1]);
          i = i + m[0].length - 1;
        }
      }
      continue;
    }
    if (mapping.startsWith("{{", i)) {
      const m = lookingAt(PLACEHOLDER, mapping, i);
      if (m) {
        const end = i + m[0].length;
        placeholders.push({
          name: m[1],
          inFilter: filters.length > 0,
          inProperty: inPropertyPosition(mapping, i, end),
          inList: brackets.includes(true),
        });
        i = end - 1;
      } else {
        stray++;
        i++;
      }
      continue;
    }
    if (c === "'" || c === '"') {
      quote = c;
    } else if (c === "/" && filters.length > 0) {
      // Jayway reads a slash at any value position of a filter as a regular expression
      quote = "/";
    } else if (c === "[" && lookingAt(FILTER_OPEN, mapping, i)) {
      const m = lookingAt(FILTER_OPEN, mapping, i);
      filters.push(1);
      i = i + m[0].length - 1;
    } else if (c === "[" && filters.length > 0) {
      brackets.push(!bracketFollowsPath(mapping, i));
    } else if (c === "]" && filters.length > 0 && brackets.length > 0) {
      brackets.pop();
    } else if (filters.length > 0 && c === "(") {
      filters[filters.length - 1]++;
    } else if (filters.length > 0 && c === ")") {
      const depth = filters[filters.length - 1] - 1;
      if (depth === 0) {
        filters.pop();
      } else {
        filters[filters.length - 1] = depth;
      }
    }
  }
  return { placeholders, quoted, stray };
}

function inPropertyPosition(mapping, index, end) {
  if (index > 0 && (isNameChar(mapping[index - 1]) || mapping[index - 1] === "]")) {
    return true;
  }
  if (end < mapping.length && isNameChar(mapping[end])) {
    return true;
  }
  const i = previousNonSpace(mapping, index - 1);
  if (i < 0) {
    return false;
  }
  const c = mapping[i];
  if (c === "." || c === "@" || c === "$") {
    return true;
  }
  return c === "[" && bracketFollowsPath(mapping, i);
}

function bracketFollowsPath(mapping, index) {
  if (index === 0) {
    return false;
  }
  const b = mapping[index - 1];
  if (/\s/.test(b)) {
    const before = previousNonSpace(mapping, index - 1);
    return before >= 0 && (mapping[before] === "@" || mapping[before] === "$");
  }
  return b === "@" || b === "$" || b === "]" || b === "." || b === "*" || isNameChar(b);
}

function isNameChar(c) {
  return /[\p{L}\p{N}_\-]/u.test(c);
}

function previousNonSpace(mapping, from) {
  let i = from;
  while (i >= 0 && /\s/.test(mapping[i])) {
    i--;
  }
  return i;
}

// As the engine's OutputSelection.endsWithElementSelector
function endsWithElementSelector(mapping) {
  if (typeof mapping !== "string") {
    return false;
  }
  const path = mapping.trim();
  if (path.endsWith(".*")) {
    return true;
  }
  if (!path.endsWith("]")) {
    return false;
  }
  let depth = 0;
  let open = -1;
  let quote = null;
  for (let i = 0; i < path.length; i++) {
    const c = path[i];
    if (quote !== null) {
      if (c === "\\") {
        i++;
      } else if (c === quote) {
        quote = null;
      }
    } else if (c === "'" || c === '"') {
      quote = c;
    } else if (c === "[") {
      if (depth++ === 0) {
        open = i;
      }
    } else if (c === "]" && depth > 0) {
      depth--;
    }
  }
  if (open < 0 || depth !== 0) {
    return false;
  }
  const inside = path.substring(open + 1, path.length - 1).trim();
  return inside === "*" || inside.startsWith("?");
}
