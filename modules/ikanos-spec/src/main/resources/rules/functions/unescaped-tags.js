/**
 * Polychro rule function: unescaped-tags
 *
 * Reports the unescaped Mustache tags of an authored document (#1461): `{{{x}}}` and `{{&x}}`,
 * and `<%&x%>` (or the like) after a delimiter change such as `{{=<% %>=}}`, which this function
 * follows as JMustache does. `{{x}}` is the one form every template site of the engine reads:
 *
 *   - where a template is rendered by JMustache (URIs, headers, parameters, text and JSON
 *     template bodies, credentials, step `with` values, lookups...), Ikanos turns HTML escaping
 *     off and encodes values itself where they go (JSON string content, form fields, path
 *     segments), in a value formatter JMustache applies to every tag form, so an unescaped tag
 *     renders as `{{x}}` and only reads as if it sent the value raw;
 *   - some sites read `{{x}}` by themselves first: in a structured JSON body (`data` as a YAML
 *     object) a string that is exactly `{{x}}` sends the value with its JSON type, or leaves the
 *     member out when the value is absent, while `"{{{x}}}"` is rendered as string content
 *     (`""` when absent); MCP prompt templates keep the extra braces of `{{{x}}}` and do not
 *     substitute `{{&x}}`; a placeholder of a JSONPath mapping filter or a REST path is `{{x}}`
 *     only.
 *
 * Flows submitted through code mode (`run-flow`) refuse unescaped tags and delimiter changes.
 *
 * Every string value and object key of the document is read, so a template site added to the
 * specification is covered. The specification's free text is skipped: a `description` or
 * `title` whose value is a string, and `examples` whose value is a list; and so is a SQL
 * `statement` string, whose tags `ikanos-sql-placeholders-bound` reports (the engine refuses
 * them). A key of that name whose value is an object (a tool or an output property named
 * `title`) is read, and nothing is skipped under a key that holds data sent as written (`with`,
 * `data`, `body`, `value`, `template`): a `with: {title: ...}` argument is checked. Literal
 * braces written before a section, inverted-section, close or comment tag (`{"a":{{{#x}}...`)
 * are not tags (#848).
 *
 * One result per string or key, at it, naming each tag and its escaped form.
 */
const FREE_TEXT_KEYS = new Set(["description", "title", "statement"]);
const DATA_KEYS = new Set(["with", "data", "body", "value", "template"]);

export default function unescapedTags(targetVal) {
  const results = [];
  walk(targetVal, [], false, results);
  return results;
}

function walk(node, path, inData, results) {
  if (typeof node === "string") {
    report(node, path, results);
    return;
  }
  if (Array.isArray(node)) {
    node.forEach((item, index) => walk(item, [...path, index], inData, results));
    return;
  }
  if (node !== null && typeof node === "object") {
    for (const [key, value] of Object.entries(node)) {
      report(key, [...path, key], results);
      if (inData || !skipped(key, value)) {
        walk(value, [...path, key], inData || DATA_KEYS.has(key), results);
      }
    }
  }
}

/** Free text of the specification: never rendered. */
function skipped(key, value) {
  return (FREE_TEXT_KEYS.has(key) && typeof value === "string")
    || (key === "examples" && Array.isArray(value));
}

function report(text, path, results) {
  const tags = unescaped(text);
  if (tags.length > 0) {
    results.push({ message: message(tags), path });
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
  return "Unescaped Mustache tag: " + unique(forms).join("; ") + ". The escaped form is the one"
    + " every template site reads: where JMustache renders the template, Ikanos encodes values"
    + " itself whatever the tag form, so an unescaped tag renders the same and only reads as if"
    + " it sent the value raw; where a site reads {{x}} by itself, it is not the same (a"
    + " structured JSON body sends a whole-string {{{x}}} as text, not as the typed value, and"
    + " keeps the member when the value is absent; an MCP prompt keeps the extra braces)."
    + " Flows submitted through code mode (run-flow) refuse it.";
}

function unique(values) {
  return [...new Set(values)];
}
