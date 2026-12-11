/**
 * Polychro rule function: consumed-mtls
 *
 * Checks the `mtls` authentication of the consumed HTTP adapters (#379). Run on the whole
 * document (`given: "$"`), it builds each result path itself, like the other functions here.
 * Select the check with `functionOptions.check`:
 *
 *   - "https-base-uri": the adapter's `baseUri` is not `https://`. The client certificate is
 *                       presented during the TLS handshake, so a plain HTTP upstream never asks
 *                       for it. A `baseUri` that starts with a binding, whole (`{{API_URL}}`) or
 *                       followed by a path (`{{API_URL}}/v2`), is checked by the engine when the
 *                       capability loads;
 *   - "binds-reference": every variable of the four PEM fields (`clientCertificate`,
 *                       `clientPrivateKey`, `clientPrivateKeyPassphrase`,
 *                       `serverCertificateAuthorities`) is a key of `binds` or `capability.binds`,
 *                       written bare (`{{KEY}}`) or with its namespace (`{{namespace.KEY}}`). The
 *                       engine renders them from the bindings alone when the adapter is built and
 *                       refuses to load the capability otherwise (`MtlsMaterial.load`). Like the
 *                       engine (`Resolver.emptyVariables`), a variable inside a `{{#section}}` or
 *                       an `{{^inverted}}` section is not checked;
 *   - "binds":          the field named by `functionOptions.field` (`clientPrivateKey`,
 *                       `clientPrivateKeyPassphrase` or `clientCertificate`) holds literal text,
 *                       besides its Mustache tags: the value is written into the capability
 *                       rather than read from a binding. A reference no binding provides is
 *                       "binds-reference"'s.
 *
 * The schema already requires `clientCertificate` and `clientPrivateKey`, and refuses `mtls` on any
 * adapter but `ConsumesHttp` and `ConsumesOas`, so no rule repeats those checks. Messages never
 * quote a value: it may be a private key.
 */
const BOUND_ROOT = /^\{\{[A-Za-z0-9_.-]+\}\}(\/[^{]*)?$/;
/** A Mustache tag: `{{{name}}}`, or `{{name}}` with an optional sigil (`#`, `^`, `/`, `&`, ...). */
const TAG = /\{\{\{\s*([^}]*?)\s*\}\}\}|\{\{\s*([#^\/!>&=]?)\s*([^}]*?)\s*\}\}/g;
/** The PEM fields of `mtls`, all rendered from the bindings when the adapter is built. */
const PEM_FIELDS = [
  "clientCertificate", "clientPrivateKey", "clientPrivateKeyPassphrase",
  "serverCertificateAuthorities",
];

export default function consumedMtls(document, options) {
  if (!document || typeof document !== "object") {
    return;
  }
  const check = options && options.check;
  const field = options && options.field;
  const bindings = collectBindings(document);
  const results = [];
  const scan = (consumes, basePath) => {
    if (!Array.isArray(consumes)) {
      return;
    }
    consumes.forEach((entry, index) => {
      if (!entry || typeof entry !== "object") {
        return;
      }
      const authentication = entry.authentication;
      if (!authentication || typeof authentication !== "object"
          || authentication.type !== "mtls") {
        return;
      }
      const at = [...basePath, index];
      if (check === "https-base-uri") {
        checkBaseUri(entry.baseUri, [...at, "baseUri"], results);
      } else if (check === "binds-reference") {
        PEM_FIELDS.forEach((name) => checkReferences(authentication[name], bindings,
          [...at, "authentication", name], name, results));
      } else if (check === "binds" && typeof field === "string") {
        checkLiteral(authentication[field], [...at, "authentication", field], field, results);
      }
    });
  };
  scan(document.consumes, ["consumes"]);
  scan(document.capability && document.capability.consumes, ["capability", "consumes"]);
  return results;
}

function checkBaseUri(baseUri, path, results) {
  if (typeof baseUri !== "string" || BOUND_ROOT.test(baseUri)) {
    return;
  }
  if (!/^https:\/\//i.test(baseUri)) {
    results.push({
      message: "An adapter with mtls authentication needs an https:// baseUri: the client "
        + "certificate is presented during the TLS handshake.",
      path,
    });
  }
}

function checkLiteral(declared, path, field, results) {
  if (typeof declared !== "string" || declared.trim() === "") {
    return;
  }
  if (declared.replace(TAG, "").trim() !== "") {
    results.push({
      message: "mtls " + field + " is written into the capability. Reference a binding key "
        + "instead, in double braces, so it stays out of source control.",
      path,
    });
  }
}

function checkReferences(declared, bindings, path, field, results) {
  if (typeof declared !== "string") {
    return;
  }
  for (const reference of topLevelVariables(declared)) {
    if (!isBound(reference, bindings)) {
      results.push({
        message: "mtls " + field + " uses the variable '" + reference + "', which no key of "
          + "'binds' or 'capability.binds' gives: the mtls material renders from bindings only, "
          + "when the capability loads.",
        path,
      });
    }
  }
}

/**
 * The variables of a template outside any section, in order and without repeats, as the engine
 * lists them (`Resolver.emptyVariables`): `{{name}}`, `{{{name}}}` and `{{&name}}`, not `.`.
 */
function topLevelVariables(template) {
  const found = [];
  let depth = 0;
  for (const match of template.matchAll(TAG)) {
    const sigil = match[1] !== undefined ? "{" : match[2];
    const name = match[1] !== undefined ? match[1] : match[3];
    if (sigil === "#" || sigil === "^") {
      depth++;
    } else if (sigil === "/") {
      depth = Math.max(0, depth - 1);
    } else if ((sigil === "" || sigil === "&" || sigil === "{") && depth === 0
        && name !== "" && name !== "." && !found.includes(name)) {
      found.push(name);
    }
  }
  return found;
}

function isBound(reference, bindings) {
  const dot = reference.indexOf(".");
  if (dot < 0) {
    return bindings.allKeys.has(reference);
  }
  const keys = bindings.byNamespace.get(reference.substring(0, dot));
  return keys !== undefined && keys.has(reference.substring(dot + 1));
}

function collectBindings(doc) {
  const result = { byNamespace: new Map(), allKeys: new Set() };
  const all = [];
  if (Array.isArray(doc.binds)) {
    all.push(...doc.binds);
  }
  if (doc.capability && Array.isArray(doc.capability.binds)) {
    all.push(...doc.capability.binds);
  }
  for (const bind of all) {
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
