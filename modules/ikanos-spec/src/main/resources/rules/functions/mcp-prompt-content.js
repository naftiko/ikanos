/**
 * Polychro rule function: mcp-prompt-content
 *
 * Checks the image and embedded-resource messages of the inline prompts of every exposed MCP
 * adapter (#1212). Messages whose value carries a {{arg}} placeholder are skipped: what they
 * render is only known at `prompts/get` time, where the engine checks it.
 *
 * Options:
 *   check: "resource"  a message's `resource` must be a URI the same adapter serves: a static
 *                      resource's URI or a file under it, a dynamic resource's URI, a URI matching
 *                      a resource template, or a `skill://` URI when the adapter publishes skills.
 *   check: "image"     a message's `image.data` must be valid base64.
 *
 * Walks both `capability.exposes` and root-level `exposes` (shared section documents).
 */
const PLACEHOLDER = /\{\{[^}]*\}\}/;
const BASE64 = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/;

export default function mcpPromptContent(targetVal, opts) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const check = opts && opts.check;
  const results = [];
  scanExposes(targetVal.exposes, ["exposes"], check, results);
  if (targetVal.capability && typeof targetVal.capability === "object") {
    scanExposes(targetVal.capability.exposes, ["capability", "exposes"], check, results);
  }
  return results;
}

function scanExposes(exposes, basePath, check, results) {
  if (!Array.isArray(exposes)) {
    return;
  }
  exposes.forEach((adapter, index) => {
    if (!adapter || adapter.type !== "mcp") {
      return;
    }
    for (const [name, prompt] of entries(adapter.prompts)) {
      if (!prompt || !Array.isArray(prompt.template)) {
        continue;
      }
      prompt.template.forEach((message, position) => {
        if (!message || typeof message !== "object") {
          return;
        }
        const path = [...basePath, index, "prompts", name, "template", position];
        if (check === "resource") {
          checkResource(adapter, name, message, path, results);
        } else if (check === "image") {
          checkImage(name, message, path, results);
        }
      });
    }
  });
}

function checkResource(adapter, promptName, message, path, results) {
  const uri = message.resource;
  if (typeof uri !== "string" || uri === "" || PLACEHOLDER.test(uri)) {
    return;
  }
  if (serves(adapter, uri)) {
    return;
  }
  results.push({
    message:
      "Prompt '" + promptName + "' embeds resource '" + uri
      + "', which this MCP adapter does not serve.",
    path: [...path, "resource"],
  });
}

function checkImage(promptName, message, path, results) {
  const image = message.image;
  if (!image || typeof image !== "object" || typeof image.data !== "string") {
    return;
  }
  if (PLACEHOLDER.test(image.data)) {
    return;
  }
  if (!BASE64.test(image.data.replace(/\s/g, ""))) {
    results.push({
      message: "Image data of prompt '" + promptName + "' is not valid base64.",
      path: [...path, "image", "data"],
    });
  }
}

/** Whether the adapter serves `uri`, by the rule resources/read uses to pick a resource. */
function serves(adapter, uri) {
  if (uri.startsWith("skill://")) {
    return entries(adapter.skills).length > 0;
  }
  for (const [, resource] of entries(adapter.resources)) {
    if (!resource || typeof resource.uri !== "string") {
      continue;
    }
    if (resource.location !== undefined) {
      if (uri === resource.uri || uri.startsWith(resource.uri + "/")) {
        return true;
      }
    } else if (templateMatches(resource.uri, uri)) {
      return true;
    }
  }
  return false;
}

/** Whether a resource URI, possibly a template with {param} parts, matches `uri`. */
function templateMatches(specUri, uri) {
  if (!specUri.includes("{")) {
    return specUri === uri;
  }
  const pattern = specUri
    .split(/(\{[^}]+\})/)
    .map((part) => (/^\{[^}]+\}$/.test(part) ? "[^/]+" : escapeRegExp(part)))
    .join("");
  return new RegExp("^" + pattern + "$").test(uri);
}

function escapeRegExp(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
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
