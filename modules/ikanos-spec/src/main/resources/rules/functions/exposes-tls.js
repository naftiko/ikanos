/**
 * Polychro rule function: exposes-tls
 *
 * Checks the `tls` block that serves an exposed adapter over HTTPS (issue #744), and the
 * adapters that send credentials without it. `options.check` selects the check:
 *
 *   - "binds-ref": every Mustache reference in `tls.serverCertificate` or `tls.serverPrivateKey`, such as
 *                  `{{TLS_PRIVATE_KEY}}` or `{{secrets.TLS_PRIVATE_KEY}}`, names a key, and
 *                  namespace when given, declared in `binds`. The engine fails to start
 *                  otherwise.
 *   - "private-key-literal": `tls.serverPrivateKey` is written into the capability instead of being
 *                  read from a binding.
 *   - "plaintext-credentials": an adapter with `authentication` listens beyond loopback without
 *                  `tls`, so its callers send their credentials in clear text unless a proxy in
 *                  front terminates TLS. An MCP adapter in `trust: forwarded` mode declares such
 *                  a gateway, so it is not reported.
 *
 * Adapters are read from `capability.exposes` and from the root `exposes` of a shared section
 * document. Messages never quote a value: it may be a secret.
 */
const REFERENCE_PATTERN = /\{\{\s*(?:([A-Za-z0-9_-]+)\.)?([A-Za-z0-9_-]+)\s*\}\}/g;

const LOOPBACK = /^(localhost|127(\.\d{1,3}){3}|::1|\[::1\])$/i;

export default function exposesTls(targetVal, options) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const check = options && options.check;
  const results = [];
  for (const { adapter, path } of adapters(targetVal)) {
    if (check === "binds-ref") {
      results.push(...checkBindsRef(targetVal, adapter, path));
    } else if (check === "private-key-literal") {
      results.push(...checkPrivateKeyLiteral(adapter, path));
    } else if (check === "plaintext-credentials") {
      results.push(...checkPlaintextCredentials(adapter, path));
    }
  }
  return results;
}

function adapters(doc) {
  const result = [];
  const collect = (exposes, prefix) => {
    if (!Array.isArray(exposes)) {
      return;
    }
    exposes.forEach((adapter, index) => {
      if (adapter && typeof adapter === "object" && !adapter.from) {
        result.push({ adapter, path: [...prefix, index] });
      }
    });
  };
  if (doc.capability && typeof doc.capability === "object") {
    collect(doc.capability.exposes, ["capability", "exposes"]);
  }
  collect(doc.exposes, ["exposes"]);
  return result;
}

function label(adapter) {
  return adapter.type + " adapter" + (adapter.namespace ? " '" + adapter.namespace + "'" : "");
}

function checkBindsRef(doc, adapter, path) {
  const tls = adapter.tls;
  if (!tls || typeof tls !== "object") {
    return [];
  }
  const bindings = collectBindings(doc);
  const results = [];
  for (const field of ["serverCertificate", "serverPrivateKey"]) {
    const value = tls[field];
    if (typeof value !== "string") {
      continue;
    }
    for (const match of value.matchAll(REFERENCE_PATTERN)) {
      const ns = match[1];
      const key = match[2];
      let message = null;
      if (ns !== undefined) {
        const keys = bindings.byNamespace.get(ns);
        if (!keys) {
          message = "tls." + field + " of the " + label(adapter) + " references binding"
            + " namespace '" + ns + "', but no entry of 'binds' declares it.";
        } else if (!keys.has(key)) {
          message = "tls." + field + " of the " + label(adapter) + " references key '" + key
            + "' on binding '" + ns + "', but that key is not declared. Add it to the keys"
            + " of the '" + ns + "' entry in capability.binds.";
        }
      } else if (!bindings.allKeys.has(key)) {
        message = "tls." + field + " of the " + label(adapter) + " references key '" + key
          + "', but no binding declares it. Add it to the keys of an entry in"
          + " 'capability.binds'.";
      }
      if (message) {
        results.push({ message, path: [...path, "tls", field] });
      }
    }
  }
  return results;
}

function checkPrivateKeyLiteral(adapter, path) {
  const tls = adapter.tls;
  if (!tls || typeof tls !== "object" || typeof tls.serverPrivateKey !== "string") {
    return [];
  }
  if (tls.serverPrivateKey.match(REFERENCE_PATTERN)) {
    return [];
  }
  return [{
    message: "tls.serverPrivateKey of the " + label(adapter) + " is written into the capability."
      + " Reference a binding key instead, such as TLS_PRIVATE_KEY in double braces, so the"
      + " key stays out of source control.",
    path: [...path, "tls", "serverPrivateKey"],
  }];
}

function checkPlaintextCredentials(adapter, path) {
  if (adapter.tls || !adapter.authentication || typeof adapter.authentication !== "object") {
    return [];
  }
  if (adapter.type === "mcp" && adapter.transport === "stdio") {
    return [];
  }
  if (adapter.trust && adapter.trust.mode === "forwarded") {
    return [];
  }
  // REST and MCP adapters, like the control adapter, listen on localhost without an address
  const address = typeof adapter.address === "string" ? adapter.address : "localhost";
  if (LOOPBACK.test(address)) {
    return [];
  }
  return [{
    message: "The " + label(adapter) + " listens on '" + address + "' and checks credentials"
      + " without tls, so callers send them in clear text unless a proxy in front of the engine"
      + " terminates TLS. Add a tls block, or listen on loopback behind that proxy.",
    path: [...path, "address"],
  }];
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
