/**
 * Polychro rule function: mcp-server-card
 *
 * Mirrors the engine's load-time checks on MCP Server Cards (SEP-2127, #1165), so a
 * card that would fail the load, or be served incomplete, is reported before the
 * capability starts. Applies to every `mcp` exposes entry that declares
 * `card`, in `capability.exposes` and in root-level `exposes`.
 *
 * functionOptions.check selects one rule:
 *   - name:          the card name must come from `card.name` or `info.publisher`,
 *                    and be reverse-DNS with exactly one slash, 3 to 200 characters
 *   - version:       `card.version` or `info.version` must be set, 255 characters at
 *                    most, and not be a range
 *   - description:   `card.description` or the entry's `description` must be set,
 *                    100 characters at most (the engine never truncates it)
 *   - title:         `card.title` or `info.display`, when set, must not be blank and be
 *                    100 characters at most (the schema does not limit `info.display`)
 *   - authenticated: `card.authenticated: true` has no effect without `authentication`
 *                    or `trust.mode: forwarded`
 *   - url:           without `trust: forwarded`, an OAuth2 `resource` or `card.url`, the card
 *                    repeats the `Host` and scheme the engine receives, which a proxy may
 *                    rewrite: warned on an `address` beyond loopback; a `card.url` written
 *                    in the capability, with no `binds` placeholder, is warned too
 *   - repository:    a repository outside github.com, gitlab.com and bitbucket.org is
 *                    left off the card
 *   - url-binds:     each placeholder of `card.url` must be a plain tag naming one key
 *                    declared in `capability.binds` (`NAME` or `namespace.NAME`), never a
 *                    whole bind namespace, as the engine refuses to load anything else
 *
 * Messages never quote a placeholder: the linter could read its double braces as one.
 */
const NAME = /^[a-zA-Z0-9.-]+\/[a-zA-Z0-9._-]+$/;
const VERSION_RANGE = /^\s*[\^~><=]|\|\||\s-\s|(^|\.)[xX*](\.|$)/;
const FORGES = new Set(["github.com", "gitlab.com", "bitbucket.org"]);
const TAG = /\{\{([\s\S]*?)\}\}/;
const PLAIN_TAG = /^\s*(?:([A-Za-z_][A-Za-z0-9_-]*)\.)?([A-Za-z_][A-Za-z0-9_-]*)\s*$/;

export default function mcpServerCard(targetVal, options) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const check = options && options.check;
  const info = targetVal.info && typeof targetVal.info === "object" ? targetVal.info : {};
  const bindings = collectBindings(targetVal);
  const results = [];
  scan(targetVal.exposes, ["exposes"], info, check, results, bindings);
  if (targetVal.capability && typeof targetVal.capability === "object") {
    scan(targetVal.capability.exposes, ["capability", "exposes"], info, check, results,
      bindings);
  }
  return results;
}

function scan(exposes, basePath, info, check, results, bindings) {
  if (!Array.isArray(exposes)) {
    return;
  }
  exposes.forEach((adapter, index) => {
    if (!adapter || adapter.type !== "mcp" || !adapter.card || typeof adapter.card !== "object") {
      return;
    }
    const card = adapter.card;
    const at = (...rest) => [...basePath, index, ...rest];
    const report = (message, path) => results.push({ message, path });
    const ns = "MCP adapter '" + adapter.namespace + "'";

    switch (check) {
      case "name": {
        if (card.name === undefined && !info.publisher) {
          report(ns + " has no card name: set info.publisher, or card.name.", at("card"));
          return;
        }
        const name = card.name !== undefined ? card.name : info.publisher + "/" + adapter.namespace;
        if (typeof name !== "string" || name.length < 3 || name.length > 200 || !NAME.test(name)) {
          report(ns + " card name '" + name + "' must be reverse-DNS with exactly one slash,"
            + " 3 to 200 characters.", at("card"));
        }
        return;
      }
      case "version": {
        const version = card.version !== undefined ? card.version : info.version;
        if (typeof version !== "string" || version.trim() === "") {
          report(ns + " has no card version: set info.version, or card.version.", at("card"));
        } else if (version.length > 255) {
          report(ns + " card version is " + version.length + " characters long, over the 255"
            + " a server card allows.", at("card"));
        } else if (VERSION_RANGE.test(version)) {
          report(ns + " card version '" + version + "' is a range; use one exact version.",
            at("card"));
        }
        return;
      }
      case "description": {
        const description = card.description !== undefined ? card.description : adapter.description;
        if (typeof description !== "string" || description.trim() === "") {
          report(ns + " has no card description: set its description, or card.description.",
            at("card"));
        } else if (description.trim().length > 100) {
          report(ns + " description is " + description.trim().length + " characters long, over"
            + " the 100 a server card allows; set a shorter card.description.", at("card"));
        }
        return;
      }
      case "title": {
        const title = card.title !== undefined ? card.title : info.display;
        if (title === undefined || title === null) {
          return;
        }
        if (typeof title !== "string" || title.trim() === "" || title.length > 100) {
          const length = typeof title === "string" ? title.length : 0;
          report(ns + " card title must be 1 to 100 characters"
            + (card.title === undefined
              ? "; info.display is " + length + " characters long, so set a shorter card.title."
              : "."), at("card"));
        }
        return;
      }
      case "authenticated": {
        const forwarded = adapter.trust && typeof adapter.trust === "object"
          && adapter.trust.mode === "forwarded";
        if (card.authenticated === true && !adapter.authentication && !forwarded) {
          report(ns + " sets card.authenticated: true without authentication or trust mode"
            + " forwarded; the card stays public.", at("card", "authenticated"));
        }
        return;
      }
      case "url": {
        const forwarded = adapter.trust && typeof adapter.trust === "object"
          && adapter.trust.mode === "forwarded";
        const oauth2 = adapter.authentication && typeof adapter.authentication === "object"
          && adapter.authentication.type === "oauth2"
          && typeof adapter.authentication.resource === "string";
        if (typeof card.url === "string" && card.url.indexOf("{{") < 0) {
          report(ns + " writes its card url '" + card.url + "' in the capability, which pins"
            + " every deployment to one host. Remove it, so the url follows each request, or"
            + " take it from binds, such as card.url: \"{{PUBLIC_MCP_URL}}\".",
            at("card", "url"));
        } else if (card.url === undefined && !forwarded && !oauth2
            && !loopback(adapter.address)) {
          report(ns + " publishes a card with no url on the address '" + adapter.address
            + "': the card repeats the Host and scheme the engine receives, which a proxy may"
            + " rewrite. Declare trust: forwarded, or authentication: oauth2, or else take"
            + " card.url from binds.", at("card"));
        }
        return;
      }
      case "repository": {
        const url = card.repositoryUrl !== undefined ? card.repositoryUrl : info.repositoryUrl;
        if (typeof url !== "string") {
          return;
        }
        const host = hostOf(url);
        if (host === null || !FORGES.has(host.replace(/^www\./, ""))) {
          report(ns + " repository '" + url + "' is not on github.com, gitlab.com or"
            + " bitbucket.org, so the card leaves it out.", at("card"));
        }
        return;
      }
      case "url-binds": {
        if (typeof card.url !== "string" || card.url.indexOf("{{") < 0) {
          return;
        }
        const path = at("card", "url");
        const tags = [];
        const tagPattern = new RegExp(TAG.source, "g");
        for (let m = tagPattern.exec(card.url); m !== null; m = tagPattern.exec(card.url)) {
          tags.push(m);
        }
        const rest = card.url.replace(new RegExp(TAG.source, "g"), "");
        if (rest.indexOf("{{") >= 0) {
          report(ns + " card url holds an unclosed placeholder.", path);
          return;
        }
        tags.forEach((tag, n) => {
          const which = "placeholder " + (n + 1) + " of " + ns + " card url";
          const match = tag[1].match(PLAIN_TAG);
          if (!match) {
            report(which + " is not a plain variable naming one binding key, such as"
              + " PUBLIC_MCP_URL or deploy.PUBLIC_MCP_URL in double braces.", path);
            return;
          }
          const bindNs = match[1];
          const key = match[2];
          if (bindNs !== undefined) {
            const keys = bindings.byNamespace.get(bindNs);
            if (!keys) {
              report(which + " references binding namespace '" + bindNs + "' but no matching"
                + " entry exists in 'capability.binds'.", path);
            } else if (!keys.has(key)) {
              report(which + " references key '" + key + "' on binding '" + bindNs + "', but"
                + " that key is not declared. Add it to capability.binds[" + bindNs + "].keys.",
                path);
            }
          } else if (!bindings.allKeys.has(key)) {
            report(which + (bindings.byNamespace.has(key)
              ? " names the whole bind namespace '" + key + "', which would publish every"
                + " value it holds; name one of its keys, such as " + key + ".PUBLIC_MCP_URL."
              : " references key '" + key + "', but no binding declares it. Add it to the"
                + " keys of an entry in 'capability.binds'."), path);
          }
        });
        return;
      }
      default:
        return;
    }
  });
}

function collectBindings(doc) {
  const result = { byNamespace: new Map(), allKeys: new Set() };
  const binds = doc.capability && typeof doc.capability === "object"
    ? doc.capability.binds : undefined;
  if (!Array.isArray(binds)) {
    return result;
  }
  for (const bind of binds) {
    if (!bind || typeof bind !== "object" || typeof bind.namespace !== "string") {
      continue;
    }
    const keys = result.byNamespace.get(bind.namespace) || new Set();
    if (bind.keys && typeof bind.keys === "object") {
      for (const k of Object.keys(bind.keys)) {
        keys.add(k);
        result.allKeys.add(k);
      }
    }
    result.byNamespace.set(bind.namespace, keys);
  }
  return result;
}

/**
 * Whether an address binds loopback only (localhost, 127.x.x.x, ::1). An adapter without an
 * address binds localhost, so none counts as loopback.
 */
function loopback(address) {
  if (address === undefined || address === null) {
    return true;
  }
  if (typeof address !== "string") {
    return false;
  }
  const host = address.trim().toLowerCase().replace(/^\[|\]$/g, "");
  return host === "localhost" || host === "::1" || /^127\.\d+\.\d+\.\d+$/.test(host);
}

function hostOf(url) {
  const match = /^https?:\/\/([^/:?#]+)/i.exec(url);
  return match ? match[1].toLowerCase() : null;
}
