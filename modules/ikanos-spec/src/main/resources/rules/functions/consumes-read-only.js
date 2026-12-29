/**
 * Spectral custom function: consumes-read-only
 *
 * Checks every `consumes` entry with `readOnly: true` (root `consumes` and
 * `capability.consumes`), as ReadOnlyConsumesValidator does in the engine:
 *
 * - `http`: each operation uses GET, HEAD or OPTIONS;
 * - `mcp`: each tool declares `hints.readOnly: true`;
 * - `sql`, `grpc`, `graphql`, `smithy`: no procedure or operation declares
 *   `readOnly: false`;
 * - no header input or API key header of the entry, and no `trustedHeaders` or `identityHeaders`
 *   entry of a REST `forward` to it, overrides the HTTP method.
 *
 * An `oas` entry shows no method, and a contract-described operation may leave
 * `readOnly` to its contract: the engine checks those.
 */
export default function consumesReadOnly(targetVal) {
  const results = [];
  if (!isObject(targetVal)) {
    return results;
  }
  const readOnly = new Set();
  const capability = isObject(targetVal.capability) ? targetVal.capability : {};
  checkConsumes(targetVal.consumes, ["consumes"], readOnly, results);
  checkConsumes(capability.consumes, ["capability", "consumes"], readOnly, results);
  checkForwards(targetVal.exposes, ["exposes"], readOnly, results);
  checkForwards(capability.exposes, ["capability", "exposes"], readOnly, results);
  return results;
}

const READ_METHODS = ["GET", "HEAD", "OPTIONS"];

/** Headers some servers take the method of a request from, whatever its own method is. */
const METHOD_OVERRIDES = ["x-http-method-override", "x-http-method", "x-method-override"];

function checkConsumes(consumes, basePath, readOnly, results) {
  if (!Array.isArray(consumes)) {
    return;
  }
  consumes.forEach((entry, index) => {
    if (!isObject(entry) || entry.readOnly !== true) {
      return;
    }
    const path = [...basePath, index];
    const namespace = typeof entry.from === "string" ? entry.as || entry.import : entry.namespace;
    readOnly.add(namespace);
    const where = "consumes '" + namespace + "' is readOnly: true, but ";
    // Every input of a contract-described entry is a header, with or without `in: header`
    const contract = ["grpc", "graphql", "smithy"].includes(entry.type);
    checkInputs(entry.inputParameters, where + "the adapter", [...path, "inputParameters"], results,
      contract);
    const authentication = isObject(entry.authentication) ? entry.authentication : {};
    if (entry.type !== "mcp" && authentication.type === "apikey"
        && String(authentication.placement).toLowerCase() !== "query"
        && overridesMethod(authentication.key)) {
      results.push({
        message: where + "its authentication sends the header '" + authentication.key
          + "', which can turn a read into a write.",
        path: [...path, "authentication", "key"],
      });
    }
    if (entry.type === "mcp") {
      eachEntry(entry.tools, (name, tool) => {
        if (!isObject(tool) || !isObject(tool.hints) || tool.hints.readOnly !== true) {
          results.push({
            message: where + "its tool '" + name + "' does not declare hints.readOnly: true.",
            path: [...path, "tools", name],
          });
        }
      });
      return;
    }
    eachEntry(entry.resources, (resourceName, resource) => {
      if (!isObject(resource)) {
        return;
      }
      const resourcePath = [...path, "resources", resourceName];
      checkInputs(resource.inputParameters, where + "its resource '" + resourceName + "'",
        [...resourcePath, "inputParameters"], results);
      eachEntry(resource.operations, (name, operation) => {
        if (!isObject(operation)) {
          return;
        }
        const operationPath = [...resourcePath, "operations", name];
        const what = where + "its operation '" + name + "'";
        // A missing method is the schema's to report
        if (typeof operation.method === "string" && !READ_METHODS.includes(operation.method)) {
          results.push({
            message: what + " uses " + operation.method + ": only GET, HEAD and OPTIONS read.",
            path: [...operationPath, "method"],
          });
        }
        checkInputs(operation.inputParameters, what, [...operationPath, "inputParameters"], results);
      });
    });
    for (const [key, noun] of [["procedures", "procedure"], ["operations", "operation"]]) {
      eachEntry(entry[key], (name, operation) => {
        if (!isObject(operation)) {
          return;
        }
        const operationPath = [...path, key, name];
        const what = where + "its " + noun + " '" + name + "'";
        if (operation.readOnly === false) {
          results.push({
            message: what + " declares readOnly: false.",
            path: [...operationPath, "readOnly"],
          });
        }
      });
    }
  });
}

/** Header inputs, keyed by name (or, in the older form, a list whose items have one). */
function checkInputs(inputs, where, path, results, onlyHeaders = false) {
  if (!inputs || typeof inputs !== "object") {
    return;
  }
  for (const [key, input] of Object.entries(inputs)) {
    if (!isObject(input) || (!onlyHeaders && String(input.in).toLowerCase() !== "header")) {
      continue;
    }
    const name = (!onlyHeaders && input.wireName) || (Array.isArray(inputs) ? input.name : key);
    if (overridesMethod(name)) {
      results.push({
        message: where + " sends the header '" + name + "', which can turn a read into a write.",
        path: [...path, Array.isArray(inputs) ? Number(key) : key],
      });
    }
  }
}

function checkForwards(exposes, basePath, readOnly, results) {
  if (!Array.isArray(exposes)) {
    return;
  }
  exposes.forEach((adapter, index) => {
    if (!isObject(adapter) || adapter.type !== "rest" || !adapter.resources) {
      return;
    }
    for (const [key, resource] of Object.entries(adapter.resources)) {
      const forward = isObject(resource) ? resource.forward : null;
      if (!isObject(forward) || !readOnly.has(forward.targetNamespace)) {
        continue;
      }
      const trusted = Array.isArray(forward.trustedHeaders) ? forward.trustedHeaders : [];
      const identity = isObject(forward.identityHeaders) ? Object.keys(forward.identityHeaders) : [];
      for (const [field, names] of [["trustedHeaders", trusted], ["identityHeaders", identity]]) {
        names.filter(overridesMethod).forEach((name) => {
          results.push({
            message: "REST resource '" + key + "' forwards the header '" + name
              + "', which can turn a read into a write, but consumes '" + forward.targetNamespace
              + "' is readOnly: true.",
            path: [...basePath, index, "resources", key, "forward", field],
          });
        });
      }
    }
  });
}

function overridesMethod(name) {
  return typeof name === "string" && METHOD_OVERRIDES.includes(name.trim().toLowerCase());
}

function eachEntry(map, visit) {
  if (isObject(map)) {
    Object.entries(map).forEach(([name, value]) => visit(name, value));
  }
}

function isObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}
