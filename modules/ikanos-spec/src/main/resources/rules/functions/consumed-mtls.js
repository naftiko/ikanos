/**
 * Polychro rule function: consumed-mtls
 *
 * Checks the `mtls` authentication of the consumed HTTP adapters (#379). Run on the whole
 * document (`given: "$"`), it builds each result path itself, like the other functions here.
 * Select the check with `functionOptions.check`:
 *
 *   - "https-base-uri": the adapter's `baseUri` is not `https://`. The client certificate is
 *                       presented during the TLS handshake, so a plain HTTP upstream never asks
 *                       for it. A `baseUri` taken whole from a binding (`{{API_URL}}`) is checked
 *                       by the engine when the capability loads;
 *   - "binds":          the field named by `functionOptions.field` (`clientPrivateKey`,
 *                       `clientPrivateKeyPassphrase` or `clientCertificate`) is not a single Mustache
 *                       expression naming a key declared in `binds` or `capability.binds`
 *                       (`{{KEY}}` or `{{namespace.KEY}}`).
 *
 * The schema already requires `clientCertificate` and `clientPrivateKey`, and refuses `mtls` on any
 * adapter but `ConsumesHttp`, so no rule repeats those checks. Messages never quote a value: it
 * may be a private key.
 */
const MUSTACHE_PATTERN = /^\{\{\s*(?:([A-Za-z0-9_-]+)\.)?([A-Za-z0-9_-]+)\s*\}\}$/;
const WHOLE_PLACEHOLDER = /^\{\{[A-Za-z0-9_.-]+\}\}$/;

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
      } else if (check === "binds" && typeof field === "string") {
        checkBinding(authentication[field], bindings, [...at, "authentication", field],
          field, results);
      }
    });
  };
  scan(document.consumes, ["consumes"]);
  scan(document.capability && document.capability.consumes, ["capability", "consumes"]);
  return results;
}

function checkBaseUri(baseUri, path, results) {
  if (typeof baseUri !== "string" || WHOLE_PLACEHOLDER.test(baseUri)) {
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

function checkBinding(declared, bindings, path, field, results) {
  if (typeof declared !== "string" || declared.trim() === "") {
    return;
  }
  const match = declared.match(MUSTACHE_PATTERN);
  if (!match) {
    results.push({
      message: "mtls " + field + " is written into the capability. Reference a binding key "
        + "instead, in double braces, so it stays out of source control.",
      path,
    });
    return;
  }
  const ns = match[1];
  const key = match[2];
  if (ns !== undefined) {
    const keys = bindings.byNamespace.get(ns);
    if (!keys) {
      results.push({
        message: "mtls " + field + " references binding namespace '" + ns
          + "', but no matching entry exists in 'binds' or 'capability.binds'.",
        path,
      });
    } else if (!keys.has(key)) {
      results.push({
        message: "mtls " + field + " references key '" + key + "' on binding '" + ns
          + "', but that key is not declared. Add it to the keys of the '" + ns
          + "' entry in capability.binds.",
        path,
      });
    }
    return;
  }
  if (!bindings.allKeys.has(key)) {
    results.push({
      message: "mtls " + field + " references key '" + key + "', but no binding declares "
        + "it. Add it to the keys of an entry in 'capability.binds'.",
      path,
    });
  }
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
