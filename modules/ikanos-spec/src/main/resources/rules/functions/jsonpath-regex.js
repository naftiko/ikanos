/**
 * Polychro rule function: jsonpath-regex
 *
 * The engine runs the regular expressions of JSONPath filters (`=~`) on RE2 (re2j), a
 * linear-time engine, in every capability (#1462), and refuses at load a pattern RE2 does not
 * compile. This function reports those patterns in the editor, before the engine refuses them:
 *
 *   - a backreference (`\1`) or a named one (`\k<name>`);
 *   - a lookahead or lookbehind (`(?=`, `(?!`, `(?<=`, `(?<!`), an atomic group (`(?>`) or a
 *     comment group (`(?#`);
 *   - a possessive quantifier (`a*+`, `a++`, `a?+`, `a{2}+`);
 *   - an inline flag other than `i`, `m` and `s` (`(?x)`, `(?u)`, `(?d)`, and `(?U)`, which
 *     means Unicode classes in Java and ungreedy in RE2);
 *   - an escape Java has and RE2 does not (`\Z`, `\G`, `\R`, `\h`, `\X`, `\e`, `\cA`, `\uFFFF`,
 *     `\N{...}`, ...), and a Java property class (`\p{IsLatin}`, `\p{InGreek}`,
 *     `\p{javaLowerCase}`, `\p{Alpha}`, ...);
 *   - a repeat count above 1000 (`a{1001}`);
 *   - the flags `x` and `U` after the closing slash (`/a/x`);
 *   - what Java, which Jayway parses the pattern with first, and RE2 read differently: `\0`
 *     and a backslash before any digit (octal escapes or backreferences), `\v` (vertical
 *     whitespace in Java, the vertical tab in RE2), `&&` or an unescaped `[` in a character
 *     class (an intersection or a union in Java; text or a POSIX class in RE2), and a
 *     counted repeat right after an inline flag group (`a(?i){2}`: nothing repeated in Java,
 *     the atom before in RE2).
 *
 * Every string of the document that starts with `$` is read as a JSONPath: a slash outside a
 * quoted string, after a filter opens (`[?`), starts a regular expression, as Jayway reads it.
 * Each finding is reported once per pattern, at the string that holds it. The engine also
 * refuses a pattern that compiles to more than 500 RE2 instructions (long or nested bounded
 * repeats, such as `a{1000}` or `(?:(?:a?){100}){50}`), which this function does not compute.
 */
const ESCAPE_LETTERS = "aftnrvxdDsSwWbBAzpPQE";
const INLINE_FLAGS = "ims";
const JAVA_POSIX = new Set(["Lower", "Upper", "ASCII", "Alpha", "Digit", "Alnum", "Punct",
  "Graph", "Print", "Blank", "Cntrl", "XDigit", "Space"]);
const REGEX_FLAGS = "dimsuxU";
const MAX_REPEAT = 1000;

export default function jsonpathRegex(targetVal) {
  const results = [];
  walk(targetVal, [], (text, path) => {
    for (const regex of regexesOf(text)) {
      const reason = re2Refusal(regex.pattern, regex.flags);
      if (reason) {
        results.push({
          message: "JSONPath '" + text + "' has a regular expression the engine refuses: "
            + reason + ". A filter's =~ runs on RE2, in linear time: no backreferences,"
            + " lookarounds, possessive quantifiers, atomic groups or Java-only escapes.",
          path,
        });
      }
    }
  });
  return results;
}

function walk(node, path, visit) {
  if (typeof node === "string") {
    if (node.trim().startsWith("$") && node.includes("/")) {
      visit(node, path);
    }
  } else if (Array.isArray(node)) {
    node.forEach((child, i) => walk(child, path.concat(i), visit));
  } else if (node && typeof node === "object") {
    for (const key of Object.keys(node)) {
      walk(node[key], path.concat(key), visit);
    }
  }
}

/** The regular expressions of a JSONPath, read as Jayway reads them. */
function regexesOf(text) {
  const found = [];
  let inFilter = false;
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    if (c === "'" || c === '"') {
      i = closing(text, i, c);
      if (i < 0) {
        break;
      }
    } else if (c === "[" && /^\[\s*\?/.test(text.slice(i))) {
      inFilter = true;
    } else if (c === "/" && inFilter) {
      const close = closing(text, i, "/");
      if (close < 0) {
        break;
      }
      let end = close + 1;
      while (end < text.length && REGEX_FLAGS.includes(text[end])) {
        end++;
      }
      found.push({ pattern: text.slice(i + 1, close), flags: text.slice(close + 1, end) });
      i = end - 1;
    }
  }
  return found;
}

/** The index of the unescaped `quote` closing the one at `start`, or -1. */
function closing(text, start, quote) {
  for (let i = start + 1; i < text.length; i++) {
    if (text[i] === "\\") {
      i++;
    } else if (text[i] === quote) {
      return i;
    }
  }
  return -1;
}

/** Why RE2 refuses `pattern` with `flags`, or null. */
function re2Refusal(pattern, flags) {
  for (const flag of flags) {
    if (flag === "x" || flag === "U") {
      return "flag " + flag + " has no linear-time equivalent";
    }
  }
  let inClass = false;
  for (let i = 0; i < pattern.length; i++) {
    const c = pattern[i];
    if (c === "\\") {
      const next = pattern[i + 1];
      if (next === undefined) {
        return null;
      }
      if (next === "Q") {
        const end = pattern.indexOf("\\E", i + 2);
        if (end < 0) {
          return null;
        }
        i = end + 1;
        continue;
      }
      if (next >= "1" && next <= "9") {
        return "backreference \\" + next;
      }
      if (next === "0") {
        return "octal escape \\0, which Java and RE2 read differently";
      }
      if (next === "v") {
        return "\\v, vertical whitespace in Java and the vertical tab in RE2";
      }
      if (/[A-Za-z]/.test(next)) {
        if (!ESCAPE_LETTERS.includes(next)) {
          return "escape \\" + next;
        }
        if (next === "p" || next === "P") {
          const name = /^\{\^?([^}]*)\}/.exec(pattern.slice(i + 2));
          if (name && (/^(Is|In|java)/.test(name[1]) || JAVA_POSIX.has(name[1]))) {
            return "property class \\" + next + "{" + name[1] + "}";
          }
        }
      }
      // \x{2014}, \p{L}: the braces are part of the escape, not a repeat
      if ((next === "x" || next === "p" || next === "P") && pattern[i + 2] === "{") {
        const close = pattern.indexOf("}", i + 3);
        if (close < 0) {
          return null;
        }
        i = close;
        continue;
      }
      i++;
      continue;
    }
    if (inClass) {
      if (c === "]") {
        inClass = false;
      } else if (c === "[") {
        return "[ in a character class, a union in Java and a POSIX class or text in RE2";
      } else if (c === "&" && pattern[i + 1] === "&") {
        return "&& in a character class, an intersection in Java and text in RE2";
      }
      continue;
    }
    if (c === "[") {
      inClass = true;
      // A ] right after [ or [^ is a literal
      if (pattern[i + 1] === "^") {
        i++;
      }
      if (pattern[i + 1] === "]") {
        i++;
      }
      continue;
    }
    if (c === "(" && pattern[i + 1] === "?") {
      const rest = pattern.slice(i + 2);
      if (/^(=|!|<=|<!)/.test(rest)) {
        return "lookaround (?" + /^(=|!|<=|<!)/.exec(rest)[1];
      }
      if (rest.startsWith(">")) {
        return "atomic group (?>";
      }
      if (rest.startsWith("#")) {
        return "comment group (?#";
      }
      const inline = /^([A-Za-z-]*)[:)]/.exec(rest);
      if (inline) {
        for (const flag of inline[1]) {
          if (flag !== "-" && !INLINE_FLAGS.includes(flag)) {
            return "inline flag " + flag;
          }
        }
        if (inline[0].endsWith(")") && /^\{\d+(,\d*)?\}/.test(rest.slice(inline[0].length))) {
          return "a counted repeat right after an inline flag group, which repeats nothing in"
            + " Java and the atom before it in RE2";
        }
      }
      continue;
    }
    if (c === "{") {
      const repeat = /^\{(\d*)(,(\d*))?\}/.exec(pattern.slice(i));
      if (repeat && (repeat[1] !== "" || repeat[3])) {
        const counts = [repeat[1], repeat[3]].filter((n) => n);
        if (counts.some((n) => Number(n) > MAX_REPEAT)) {
          return "repeat count " + repeat[0] + " above " + MAX_REPEAT;
        }
        const after = i + repeat[0].length;
        if (pattern[after] === "+") {
          return "possessive quantifier " + repeat[0] + "+";
        }
        i = after - 1;
      }
      continue;
    }
    if ((c === "*" || c === "+" || c === "?") && pattern[i + 1] === "+") {
      return "possessive quantifier " + c + "+";
    }
    if ((c === "*" || c === "+" || c === "?") && pattern[i + 1] === "?") {
      // A lazy quantifier: its ? is not a quantifier of its own
      i++;
    }
  }
  return null;
}
