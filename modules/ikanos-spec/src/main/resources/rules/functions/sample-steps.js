/**
 * Polychro rule function: sample-steps
 *
 * Checks the `sample` steps of a document, wherever they are declared (tools, resources,
 * operations, aggregate flows), as map or list entries of a `steps` block.
 *
 * Options:
 *   check: "no-bindings"  A step's message texts and `systemPrompt` must not read a binding
 *                         (`{{KEY}}`, `{{namespace.KEY}}`): they are sent to the client, which
 *                         hands them to a model of its choice and may show or log them, so they
 *                         must never carry a credential.
 *
 * Returns paths relative to the document root, the node the rule targets.
 */

const VARIABLE = /\{\{\s*[#^/&{]?\s*([^\s}]+)\s*\}?\}\}/g;

function entries(collection) {
  if (Array.isArray(collection)) {
    return collection.map((value, index) => ({ value, locator: index }));
  }
  if (collection && typeof collection === "object") {
    return Object.keys(collection).map((key) => ({ value: collection[key], locator: key }));
  }
  return [];
}

/** Every sample step of the document, with its path. */
function sampleSteps(node, path, found) {
  if (Array.isArray(node)) {
    node.forEach((item, index) => sampleSteps(item, path.concat(index), found));
    return found;
  }
  if (!node || typeof node !== "object") {
    return found;
  }
  for (const key of Object.keys(node)) {
    const value = node[key];
    if (key === "steps") {
      for (const entry of entries(value)) {
        if (entry.value && entry.value.type === "sample") {
          found.push({ step: entry.value, path: path.concat("steps", entry.locator) });
        }
      }
    }
    sampleSteps(value, path.concat(key), found);
  }
  return found;
}

/** The binding keys and namespaces the document declares. */
function bindings(doc) {
  const names = new Set();
  const lists = [];
  if (doc && doc.capability && Array.isArray(doc.capability.binds)) {
    lists.push(doc.capability.binds);
  }
  if (doc && Array.isArray(doc.binds)) {
    lists.push(doc.binds);
  }
  for (const binds of lists) {
    for (const bind of binds) {
      if (!bind || typeof bind !== "object") continue;
      if (typeof bind.namespace === "string") names.add(bind.namespace);
      if (bind.keys && typeof bind.keys === "object") {
        Object.keys(bind.keys).forEach((key) => names.add(key));
      }
    }
  }
  return names;
}

/** The templates a step sends the client, with their paths relative to the step. */
function templates(step) {
  const found = [];
  if (typeof step.systemPrompt === "string") {
    found.push({ text: step.systemPrompt, path: ["systemPrompt"] });
  }
  if (Array.isArray(step.messages)) {
    step.messages.forEach((message, index) => {
      if (message && typeof message.text === "string") {
        found.push({ text: message.text, path: ["messages", index, "text"] });
      }
    });
  }
  return found;
}

export default function sampleStepsRule(targetVal, options) {
  if (!targetVal || typeof targetVal !== "object") return;
  const check = options && options.check;
  const results = [];
  if (check !== "no-bindings") return results;
  const bound = bindings(targetVal);
  if (bound.size === 0) return results;
  for (const { step, path } of sampleSteps(targetVal, [], [])) {
    const name = typeof step.name === "string" ? step.name : path[path.length - 1];
    for (const template of templates(step)) {
      for (const match of template.text.matchAll(VARIABLE)) {
        const variable = match[1];
        if (bound.has(variable.split(".")[0])) {
          results.push({
            message: "Sample step '" + name + "': it sends the binding {{" + variable
              + "}} to the client's model; never send a credential to a client.",
            path: path.concat(template.path),
          });
        }
      }
    }
  }
  return results;
}
