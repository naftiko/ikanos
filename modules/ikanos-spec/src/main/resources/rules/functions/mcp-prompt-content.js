/**
 * Polychro rule function: mcp-prompt-content
 *
 * Checks the image and embedded-resource messages of the inline prompts of every exposed MCP
 * adapter (#1212), and the image, audio and embedded-resource items of every tool's declared
 * `content` (#1214), which take the same shapes. What a value with a {{name}} placeholder
 * renders is only known at `prompts/get` or `tools/call` time, where the engine checks it.
 *
 * Options:
 *   check: "resource"  a message's `resource` must be a URI the same adapter serves: a static
 *                      resource's URI or a file under it, a dynamic resource's URI, a URI matching
 *                      a resource template, or `skill://<name>/...` for a skill the adapter
 *                      publishes. For a URI with a placeholder, only the literal text before the
 *                      first placeholder is checked: some resource must be able to start with it.
 *   check: "image"     a message's `image.data` must be valid, padded base64 (the engine refuses
 *                      unpadded data too).
 *   check: "tool-resource"  the same as "resource", for a tool `content` item's `resource`.
 *   check: "tool-media"     the same as "image", for a tool `content` item's `image.data` and
 *                           `audio.data`.
 *
 * Walks both `capability.exposes` and root-level `exposes` (shared section documents).
 */
const PLACEHOLDER = /\{\{[^}]*\}\}/;
const SKILL = "skill://";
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
    if (check === "tool-resource" || check === "tool-media") {
      scanTools(adapter, [...basePath, index], check, results);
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
          checkResource(adapter, "Prompt '" + name + "'", message, path, results);
        } else if (check === "image") {
          checkImage(name, message, path, results);
        }
      });
    }
  });
}

function scanTools(adapter, adapterPath, check, results) {
  for (const [name, tool] of entries(adapter.tools)) {
    if (!tool || !Array.isArray(tool.content)) {
      continue;
    }
    // A tool written as a list carries its name in `name`
    const toolName = typeof tool.name === "string" ? tool.name : name;
    tool.content.forEach((item, position) => {
      if (!item || typeof item !== "object") {
        return;
      }
      const path = [...adapterPath, "tools", name, "content", position];
      if (check === "tool-resource") {
        checkResource(adapter, "Tool '" + toolName + "'", item, path, results);
      } else {
        checkMedia("tool '" + toolName + "'", item, "image", path, results);
        checkMedia("tool '" + toolName + "'", item, "audio", path, results);
      }
    });
  }
}

function checkResource(adapter, owner, message, path, results) {
  const uri = message.resource;
  if (typeof uri !== "string" || uri === "") {
    return;
  }
  const placeholder = uri.search(PLACEHOLDER);
  if (placeholder >= 0 ? mayServe(adapter, uri.slice(0, placeholder)) : serves(adapter, uri)) {
    return;
  }
  results.push({
    message: owner + " embeds resource '" + uri + "', which this MCP adapter does not serve.",
    path: [...path, "resource"],
  });
}

function checkImage(promptName, message, path, results) {
  checkMedia("prompt '" + promptName + "'", message, "image", path, results);
}

/** Checks the base64 `data` of an `image` or `audio` object. */
function checkMedia(owner, holder, kind, path, results) {
  const media = holder[kind];
  if (!media || typeof media !== "object" || typeof media.data !== "string") {
    return;
  }
  if (PLACEHOLDER.test(media.data)) {
    return;
  }
  if (!BASE64.test(media.data.replace(/\s/g, ""))) {
    results.push({
      message: (kind === "image" ? "Image" : "Audio") + " data of " + owner
        + " is not valid base64.",
      path: [...path, kind, "data"],
    });
  }
}

/** Whether the adapter serves `uri`, by the rule resources/read uses to pick a resource. */
function serves(adapter, uri) {
  if (uri.startsWith(SKILL)) {
    const rest = uri.slice(SKILL.length);
    const slash = rest.indexOf("/");
    const name = slash < 0 ? rest : rest.slice(0, slash);
    if (reExposesSkill(adapter, name)) {
      // A skill that re-exposes a consumed one serves its SKILL.md alone
      return slash >= 0 && rest.slice(slash + 1) === "SKILL.md";
    }
    return publishesSkill(adapter, name);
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

/**
 * Whether some URI the adapter serves can start with `prefix`, the literal text of a URI before
 * its first placeholder. A prefix without a complete scheme (`://`) is not checked.
 */
function mayServe(adapter, prefix) {
  if (!prefix.includes("://")) {
    return true;
  }
  if (prefix.startsWith(SKILL)) {
    const rest = prefix.slice(SKILL.length);
    const slash = rest.indexOf("/");
    if (slash < 0) {
      return entries(adapter.skills).some(([name]) => String(name).startsWith(rest));
    }
    const name = rest.slice(0, slash);
    if (reExposesSkill(adapter, name)) {
      return "SKILL.md".startsWith(rest.slice(slash + 1));
    }
    return publishesSkill(adapter, name);
  }
  for (const [, resource] of entries(adapter.resources)) {
    if (!resource || typeof resource.uri !== "string") {
      continue;
    }
    // A template can only be matched past its first {param}: compare literal parts only
    const literal = resource.uri.split("{")[0];
    const fixed = resource.location !== undefined || !resource.uri.includes("{");
    if (literal.startsWith(prefix) || (prefix.startsWith(literal)
        && (resource.location !== undefined || !fixed))) {
      return true;
    }
  }
  return false;
}

/** Whether the skill `name` of the adapter re-exposes a consumed MCP skill (`call`). */
function reExposesSkill(adapter, name) {
  return entries(adapter.skills).some(([key, skill]) => String(key) === name && skill
    && typeof skill.call === "string");
}

function publishesSkill(adapter, name) {
  return entries(adapter.skills).some(([key]) => String(key) === name);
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
  // `pattern` is built from escapeRegExp output and `[^/]+`, so it matches literally.
  // nosemgrep: javascript.lang.security.audit.detect-non-literal-regexp.detect-non-literal-regexp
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
