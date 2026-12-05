/**
 * Polychro rule function: mcp-prompt-steps
 *
 * Enforces `ikanos-mcp-prompt-argument-step-name`: an exposed MCP prompt must not declare an
 * argument named like one of its steps (#1307). Only declared arguments are rendered, and a step's
 * output reaches the template under the step's name ({{step-name}}, {{step-name.field}}), so an
 * argument of the same name would let the caller fill the step's placeholder whenever the step
 * stores no output. Mirrors the engine's PromptSteps.requireDistinctNames, which refuses such a
 * prompt at load.
 *
 * Walks both `capability.exposes` and root-level `exposes` (shared section documents).
 */
export default function mcpPromptSteps(targetVal) {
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
    for (const [name, prompt] of entries(adapter.prompts)) {
      if (!prompt || typeof prompt !== "object") {
        continue;
      }
      const steps = prompt.steps && typeof prompt.steps === "object" ? prompt.steps : {};
      for (const [argument] of entries(prompt.arguments)) {
        if (Object.prototype.hasOwnProperty.call(steps, argument)) {
          results.push({
            message: "MCP prompt '" + name + "' declares the argument '" + argument
              + "' and a step of the same name; rename one, so that the caller cannot fill"
              + " what the step produces.",
            path: [...basePath, index, "prompts", name, "arguments", argument],
          });
        }
      }
    }
  });
}

function entries(collection) {
  if (collection && typeof collection === "object" && !Array.isArray(collection)) {
    return Object.entries(collection);
  }
  return [];
}
