/**
 * Polychro rule function: mcp-completions
 *
 * Enforces `ikanos-mcp-resource-completions-template-variable`: the `completions` of an exposed
 * MCP resource are keyed by the variables of its URI template, so each key must be a
 * `{variable}` of the resource's `uri`. A resource without a templated URI has no variables
 * and takes no `completions`: `completion/complete` only completes resource templates.
 *
 * Walks both `capability.exposes` and root-level `exposes` (shared section documents).
 * Resources are a keyed map; an array is also accepted for robustness.
 */
const VARIABLE = /\{([a-zA-Z0-9_]+)\}/g;

export default function mcpCompletions(targetVal) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }

  const results = [];
  scanExposes(targetVal.exposes, ["exposes"], results);
  if (targetVal.capability && typeof targetVal.capability === "object") {
    scanExposes(targetVal.capability.exposes, ["capability", "exposes"], results);
  }
  return results;
}

function scanExposes(exposes, basePath, results) {
  if (!Array.isArray(exposes)) {
    return;
  }
  exposes.forEach((adapter, index) => {
    if (!adapter || adapter.type !== "mcp") {
      return;
    }
    for (const [key, resource] of entries(adapter.resources)) {
      if (!resource || !resource.completions || typeof resource.completions !== "object"
          || Array.isArray(resource.completions)) {
        continue;
      }
      const uri = typeof resource.uri === "string" ? resource.uri : "";
      const variables = new Set([...uri.matchAll(VARIABLE)].map((match) => match[1]));
      const path = [...basePath, index, "resources", key, "completions"];
      if (variables.size === 0) {
        results.push({
          message: "MCP resource '" + key + "' declares completions, but its uri '" + uri
            + "' is not a template: only resource templates are completed.",
          path,
        });
        continue;
      }
      for (const variable of Object.keys(resource.completions)) {
        if (!variables.has(variable)) {
          results.push({
            message: "MCP resource '" + key + "' declares completions for '" + variable
              + "', which is not a variable of its uri '" + uri + "'.",
            path: [...path, variable],
          });
        }
      }
    }
  });
}

function entries(collection) {
  if (Array.isArray(collection)) {
    return collection.map((value, i) => [i, value]);
  }
  if (collection && typeof collection === "object") {
    return Object.entries(collection);
  }
  return [];
}
