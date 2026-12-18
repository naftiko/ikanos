/**
 * Polychro rule function: aggregate-contract
 *
 * Checks that the aggregates of a document implement contract aggregates (issue #1292).
 * A contract is an aggregate that declares flow names, inputs and outputs, often with mock
 * values; implementations declare the same flows against a real backend, one per backend, and
 * a capability imports one of them. An implementation is paired with the contract aggregate
 * of the same namespace, or of the namespace that `implementations` maps it to. Import entries
 * (`from`) are not followed: lint the implementation files themselves.
 *
 * Options:
 * - `contracts`: the contract aggregates, as a list of aggregates, a shared aggregates
 *   document (`aggregates: [...]`), a capability (`capability.aggregates`) or one aggregate.
 * - `implementations`: optional map from an implementation namespace to the contract
 *   namespace it implements, for implementations that do not reuse the contract's namespace.
 *
 * A finding is anything a caller written against the contract would trip on:
 * - a contract flow the implementation lacks;
 * - a contract input the implementation lacks, declares with another type (nested properties
 *   and array items included), or requires where the contract makes it optional;
 * - an input the implementation requires that the contract does not declare;
 * - a contract output the implementation lacks or declares with another type, nested
 *   properties and array items included.
 * Extra flows, extra optional inputs and extra outputs are allowed.
 *
 * Shapes: inputs default to `type: string` and `required: false`, as in the specification.
 * `schema: name` is resolved against the aggregate's `definitions.schemas`. A flow's outputs
 * are a call-mode list of mapped outputs (one object gives its properties), or a steps-mode or
 * mock-mode map of named outputs; a steps-mode array's `items` map gives the item properties.
 * In outputs, `integer` counts as `number`, as Ikanos advertises it. An input may be wider
 * than the contract's, not narrower: `number` accepts an `integer`, and a top-level `string`
 * accepts a `number`, an `integer` or a `boolean`, which it receives as text. A contract is
 * read from its first output entry. Where the implementation declares no shape, it accepts any
 * value and nothing below it is compared: a flow without `outputParameters`, an output object
 * without properties (or with empty ones and a mapping), an array without items, an input
 * object without properties.
 */
export default function aggregateContract(targetVal, options) {
  if (!targetVal || typeof targetVal !== "object") {
    return [];
  }
  const contracts = contractAggregates(options && options.contracts);
  if (contracts.size === 0) {
    return [];
  }
  const mapping =
    options && options.implementations && typeof options.implementations === "object"
      ? options.implementations
      : {};

  const results = [];
  const sections = [
    { list: targetVal.aggregates, base: ["aggregates"] },
    {
      list: targetVal.capability && targetVal.capability.aggregates,
      base: ["capability", "aggregates"],
    },
  ];
  for (const { list, base } of sections) {
    if (!Array.isArray(list)) {
      continue;
    }
    list.forEach((aggregate, index) => {
      if (!isAggregate(aggregate)) {
        return;
      }
      const mapped = own(mapping, aggregate.namespace);
      const contractName = typeof mapped === "string" ? mapped : aggregate.namespace;
      const contract = contracts.get(contractName);
      if (contract) {
        compareAggregate(contract, aggregate, [...base, index], results);
      }
    });
  }
  return results;
}

/** A map that holds only its own keys, so input and output names never meet Object.prototype. */
function dict() {
  return Object.create(null);
}

function own(map, key) {
  return map && Object.prototype.hasOwnProperty.call(map, key) ? map[key] : undefined;
}

function contractAggregates(source) {
  const found = new Map();
  let list = [];
  if (Array.isArray(source)) {
    list = source;
  } else if (source && typeof source === "object") {
    if (Array.isArray(source.aggregates)) {
      list = source.aggregates;
    } else if (source.capability && Array.isArray(source.capability.aggregates)) {
      list = source.capability.aggregates;
    } else {
      list = [source];
    }
  }
  for (const aggregate of list) {
    if (isAggregate(aggregate)) {
      found.set(aggregate.namespace, aggregate);
    }
  }
  return found;
}

function isAggregate(node) {
  return (
    node &&
    typeof node === "object" &&
    typeof node.namespace === "string" &&
    node.flows &&
    typeof node.flows === "object" &&
    typeof node.from !== "string"
  );
}

function schemasOf(aggregate) {
  return aggregate.definitions && aggregate.definitions.schemas &&
    typeof aggregate.definitions.schemas === "object"
    ? aggregate.definitions.schemas
    : {};
}

function compareAggregate(contract, aggregate, path, results) {
  const subject =
    "Aggregate '" + aggregate.namespace + "' does not match contract '" + contract.namespace + "'";
  const contractSchemas = schemasOf(contract);
  const schemas = schemasOf(aggregate);
  for (const flowName of Object.keys(contract.flows)) {
    const expected = contract.flows[flowName];
    const actual = own(aggregate.flows, flowName);
    if (!actual || typeof actual !== "object") {
      results.push({
        message: subject + ": flow '" + flowName + "' is missing.",
        path: [...path, "flows"],
      });
      continue;
    }
    const flowPath = [...path, "flows", flowName];
    const where = subject + ", flow '" + flowName + "'";
    compareInputs(
      inputs(expected || {}, contract, contractSchemas),
      inputs(actual, aggregate, schemas),
      where,
      flowPath,
      results,
    );
    const expectedOutputs =
      outputs((expected || {}).outputParameters, contractSchemas)[0] || dict();
    const alternatives = outputs(actual.outputParameters, schemas);
    alternatives.forEach((actualOutputs, index) => {
      if (actualOutputs === null) {
        return;
      }
      const outputPath = Array.isArray(actual.outputParameters)
        ? [...flowPath, "outputParameters", index]
        : [...flowPath, "outputParameters"];
      for (const [name, want] of Object.entries(expectedOutputs)) {
        const got = own(actualOutputs, name);
        if (!got) {
          results.push({ message: where + ": output '" + name + "' is missing.", path: outputPath });
          continue;
        }
        compareShape(want, got, where, "output", name, outputPath, results, outputTypeMatches);
      }
    });
  }
}

/**
 * Effective inputs of a flow, each with its shape, whether it is required, and where it is
 * declared: its own `inputParameters`, else the `inputParameterSets` it lists, else the flow.
 */
function inputs(flow, aggregate, schemas) {
  const merged = dict();
  const sets =
    aggregate.definitions && aggregate.definitions.inputParameterSets
      ? aggregate.definitions.inputParameterSets
      : {};
  if (Array.isArray(flow.inputParameterSets)) {
    for (const name of flow.inputParameterSets) {
      const set = own(sets, name);
      if (set && typeof set === "object") {
        for (const [input, spec] of Object.entries(set)) {
          merged[input] = { spec, at: ["inputParameterSets"] };
        }
      }
    }
  }
  if (flow.inputParameters && typeof flow.inputParameters === "object") {
    for (const [input, spec] of Object.entries(flow.inputParameters)) {
      merged[input] = { spec, at: ["inputParameters", input] };
    }
  }
  const normalized = dict();
  for (const [name, { spec, at }] of Object.entries(merged)) {
    const s = spec && typeof spec === "object" ? spec : {};
    const shape = shapeOf(s, schemas, true);
    if (!shape.type) {
      shape.type = "string";
    }
    normalized[name] = { shape, required: s.required === true, at };
  }
  return normalized;
}

function compareInputs(expected, actual, where, flowPath, results) {
  for (const [name, want] of Object.entries(expected)) {
    const got = own(actual, name);
    if (!got) {
      results.push({ message: where + ": input '" + name + "' is missing.", path: flowPath });
      continue;
    }
    const inputPath = [...flowPath, ...got.at];
    compareShape(want.shape, got.shape, where, "input", name, inputPath, results, inputTypeMatches);
    if (got.required && !want.required) {
      results.push({
        message: where + ": input '" + name + "' is required, the contract makes it optional.",
        path: inputPath,
      });
    }
  }
  for (const [name, got] of Object.entries(actual)) {
    if (got.required && !own(expected, name)) {
      results.push({
        message:
          where + ": input '" + name + "' is required, and the contract does not declare it.",
        path: [...flowPath, ...got.at],
      });
    }
  }
}

/**
 * The results a flow may return, each as a map from output name to shape, or null when it has
 * no shape to compare. A call-mode list of mapped outputs gives one result per reachable entry:
 * the engine returns the first entry that maps to a value, and moves to the next one only when
 * an entry maps to null. An object with properties and an entry with a `value` always yield a
 * value, and so does an object with empty properties and no mapping, which yields {}: the
 * entries after them are never reached. An object entry gives its properties; any
 * other entry is the result itself under the name '(result)'. A steps-mode or mock-mode map
 * gives one result, its named outputs. No `outputParameters`, an empty list or map, or an
 * object without properties has no shape: the flow may return anything.
 */
function outputs(declared, schemas) {
  if (Array.isArray(declared)) {
    const results = [];
    for (const entry of declared) {
      if (!entry || typeof entry !== "object") {
        continue;
      }
      const shape = shapeOf(entry, schemas, false);
      if (shape.type === "object" && shape.properties) {
        results.push(Object.assign(dict(), shape.properties));
      } else if (shape.type === "object") {
        // Without properties, an object returns what its mapping selects, so anything; with
        // empty properties and no mapping, it returns {}, so no output at all.
        results.push(entry.properties && typeof entry.mapping !== "string" ? dict() : null);
      } else {
        const single = dict();
        single["(result)"] = shape;
        results.push(single);
      }
      // These always yield a value: a `value`, an object with properties, or an object with
      // empty properties and no mapping, which yields {}.
      if ("value" in entry || (shape.type === "object" && (shape.properties ||
        (entry.properties && typeof entry.mapping !== "string")))) {
        break;
      }
    }
    return results.length > 0 ? results : [null];
  }
  if (declared && typeof declared === "object" && Object.keys(declared).length > 0) {
    const named = dict();
    for (const [name, spec] of Object.entries(declared)) {
      named[name] = shapeOf(spec, schemas, false);
    }
    return [named];
  }
  return [null];
}

/**
 * The shape of an input, an output or a schema: its type, its properties and its items, with
 * `schema: name` resolved against `schemas`. A steps-mode `items` map (named properties
 * without a `type`) is an object with those properties. Outputs count `integer` as `number`.
 */
function shapeOf(spec, schemas, isInput, seen) {
  let s = spec && typeof spec === "object" ? spec : {};
  const visited = seen || new Set();
  while (typeof s.schema === "string") {
    const { schema, ...rest } = s;
    if (visited.has(schema)) {
      return {};
    }
    visited.add(schema);
    const resolved = own(schemas, schema);
    const base = resolved && typeof resolved === "object" ? resolved : {};
    s = Object.assign({}, base, rest);
    if (typeof rest.required === "boolean" && Array.isArray(base.required)) {
      // An input's own `required: true` says the input is required; the schema's list names
      // the properties it requires.
      s.required = base.required;
    }
  }
  let type = typeof s.type === "string" ? s.type : undefined;
  // An output without a type takes it from its properties or items. An input without a type is
  // a string, whatever else it declares, as the engine reads it.
  if (!type && !isInput && s.properties) {
    type = "object";
  } else if (!type && !isInput && s.items) {
    type = "array";
  }
  if (!isInput && type === "integer") {
    type = "number";
  }
  const result = { type };
  // Names an object requires: `requiredProperties` on an input, `required` in a schema below it.
  const required = isInput && Array.isArray(s.requiredProperties)
    ? s.requiredProperties
    : Array.isArray(s.required) ? s.required : null;
  if (required) {
    result.required = required.filter((r) => typeof r === "string");
  }
  // Empty properties shape nothing: the engine returns what the mapping selects, as is.
  if (s.properties && typeof s.properties === "object" && Object.keys(s.properties).length > 0) {
    result.properties = dict();
    for (const [name, child] of Object.entries(s.properties)) {
      result.properties[name] = shapeOf(child, schemas, isInput, new Set(visited));
    }
  }
  if (s.items && typeof s.items === "object") {
    result.items = isPropertyMap(s.items)
      ? shapeOf({ type: "object", properties: s.items }, schemas, isInput, new Set(visited))
      : shapeOf(s.items, schemas, isInput, new Set(visited));
  }
  return result;
}

/**
 * A steps-mode `items`: a map of named outputs rather than one declaration, told apart as the
 * engine does (OutputParameterDeserializer.isOrchestratedItemsMap): a declaration has a textual
 * `type`, while every entry of the map is an object, including a property named `type`.
 */
function isPropertyMap(items) {
  if (typeof items.type === "string") {
    return false;
  }
  const values = Object.values(items);
  return values.length > 0 && values.every((v) => v && typeof v === "object" && !Array.isArray(v));
}

function compareShape(want, got, where, label, name, path, results, typeMatches) {
  if (want.type && got.type && !typeMatches(want.type, got.type)) {
    results.push({
      message:
        where + ": " + label + " '" + name + "' is '" + got.type + "', the contract says '" +
        want.type + "'.",
      path,
    });
    return;
  }
  if (label === "input" && got.required) {
    const allowed = new Set(want.required || []);
    for (const property of got.required) {
      if (!allowed.has(property)) {
        const declared = want.properties && own(want.properties, property);
        results.push({
          message:
            where + ": input '" + name + "." + property + "' is required, " +
            (declared ? "the contract makes it optional." : "and the contract does not declare it."),
          path,
        });
      }
    }
  }
  if (want.properties && got.properties) {
    for (const [property, wantChild] of Object.entries(want.properties)) {
      const full = name + "." + property;
      const gotChild = own(got.properties, property);
      if (!gotChild) {
        results.push({ message: where + ": " + label + " '" + full + "' is missing.", path });
        continue;
      }
      compareShape(wantChild, gotChild, where, label, full, path, results, nested(typeMatches));
    }
  }
  if (got.items && (want.items || label === "input")) {
    // An input's items are compared even when the contract declares none, for what they require.
    compareShape(want.items || {}, got.items, where, label, name + "[]", path, results,
      nested(typeMatches));
  }
}

/** An output may be what the contract says; `integer` was already folded into `number`. */
function outputTypeMatches(contractType, actualType) {
  return contractType === actualType;
}

/**
 * An input may be wider than the contract's: `number` accepts every `integer`, and a top-level
 * `string` accepts a `number`, an `integer` or a `boolean`, which the engine writes as text.
 * Below the top level, the engine converts nothing, so `string` takes only a string.
 */
function inputTypeMatches(contractType, actualType) {
  return (
    nestedInputTypeMatches(contractType, actualType) ||
    (actualType === "string" && ["number", "integer", "boolean"].includes(contractType))
  );
}

function nestedInputTypeMatches(contractType, actualType) {
  return contractType === actualType || (contractType === "integer" && actualType === "number");
}

/** The type comparison for the properties and items below a node. */
function nested(typeMatches) {
  return typeMatches === inputTypeMatches ? nestedInputTypeMatches : typeMatches;
}
