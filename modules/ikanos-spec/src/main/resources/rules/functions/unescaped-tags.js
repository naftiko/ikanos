/**
 * Polychro rule function: unescaped-tags
 *
 * Reports the unescaped Mustache tags of an authored document (#1461): `{{{x}}}` and `{{&x}}`,
 * and `<%&x%>` (or the like) after a delimiter change such as `{{=<% %>=}}`, which this function
 * follows as JMustache does. Ikanos turns Mustache's HTML escaping off and encodes values itself
 * where they go (JSON string content, form fields, path segments), in a value formatter that
 * JMustache applies to every tag form alike, so an unescaped tag renders exactly as `{{x}}`: it
 * sends nothing raw and only reads as if it did. Flows submitted through code mode (`run-flow`)
 * refuse it.
 *
 * Every string of the document is read as a template, wherever it is: the engine renders
 * templates in many fields (consumed URIs, headers, parameters and bodies, credentials, step
 * `with` values, lookups, MCP content, bindings...). Free-text fields that are never rendered are
 * skipped: `description`, `title`, `summary` and `label`, and so is a SQL `statement`, whose
 * tags `ikanos-sql-placeholders-bound` reports (the engine refuses them). Literal braces written before a
 * section, inverted-section, close or comment tag (`{"a":{{{#x}}...`) are not tags (#848).
 *
 * One result per string, at that string, naming each tag and its escaped form.
 */
const SKIPPED_KEYS = new Set(["description", "title", "summary", "label", "statement"]);

export default function unescapedTags(targetVal) {
  const results = [];
  walk(targetVal, [], results);
  return results;
}

function walk(node, path, results) {
  if (typeof node === "string") {
    const tags = unescaped(node);
    if (tags.length > 0) {
      results.push({ message: message(tags), path });
    }
    return;
  }
  if (Array.isArray(node)) {
    node.forEach((item, index) => walk(item, [...path, index], results));
    return;
  }
  if (node !== null && typeof node === "object") {
    for (const [key, value] of Object.entries(node)) {
      if (!SKIPPED_KEYS.has(key)) {
        walk(value, [...path, key], results);
      }
    }
  }
}

/**
 * The unescaped tags of a template, in order, each as { written, escaped }. Follows delimiter
 * changes; stops at the first tag that does not close, as JMustache would fail there.
 */
function unescaped(text) {
  const found = [];
  let open = "{{";
  let close = "}}";
  let i = 0;
  while (i < text.length) {
    const start = text.indexOf(open, i);
    if (start < 0) {
      break;
    }
    if (open === "{{" && text[start + 2] === "{") {
      let end = start;
      while (text[end] === "{") {
        end++;
      }
      if ("#^/!".includes(text[end] || "")) {
        // Literal braces before a section, close or comment tag: the tag itself is read next
        i = end - 2;
        continue;
      }
      const closeAt = text.indexOf("}}}", end);
      if (closeAt < 0) {
        break;
      }
      const name = text.substring(end, closeAt).trim();
      found.push({ written: text.substring(start, closeAt + 3), escaped: "{{" + name + "}}" });
      i = closeAt + 3;
      continue;
    }
    const after = start + open.length;
    const closeAt = text.indexOf(close, after);
    if (closeAt < 0) {
      break;
    }
    const tag = text.substring(after, closeAt).trim();
    if (tag.startsWith("&")) {
      found.push({
        written: text.substring(start, closeAt + close.length),
        escaped: open + tag.substring(1).trim() + close,
      });
    } else if (tag.length > 1 && tag.startsWith("=") && tag.endsWith("=")) {
      const delims = tag.substring(1, tag.length - 1).trim().split(/\s+/);
      if (delims.length === 2) {
        open = delims[0];
        close = delims[1];
      }
    }
    i = closeAt + close.length;
  }
  return found;
}

function message(tags) {
  const forms = tags.map((tag) => "write " + tag.escaped + " for " + tag.written);
  return "Unescaped Mustache tag: " + unique(forms).join("; ") + ". Ikanos encodes values"
    + " itself where they go (JSON strings, form fields, path segments), whatever the tag form,"
    + " so an unescaped tag renders exactly as the escaped one and only reads as if it sent the"
    + " value raw. Flows submitted through code mode (run-flow) refuse it.";
}

function unique(values) {
  return [...new Set(values)];
}
