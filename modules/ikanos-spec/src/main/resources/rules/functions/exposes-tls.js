/**
 * Polychro rule function: exposes-tls
 *
 * Checks the `tls` block that serves an exposed adapter over HTTPS (issue #744, and the client
 * certificate authorities of mutual TLS, #1371), and the
 * adapters that send credentials without it. `options.check` selects the check:
 *
 *   - "binds-ref": every Mustache reference in `tls.serverCertificate`, `tls.serverPrivateKey` or
 *                  `tls.clientCertificateAuthorities`, such as
 *                  `{{TLS_PRIVATE_KEY}}` or `{{secrets.TLS_PRIVATE_KEY}}`, names a key, and
 *                  namespace when given, declared in `binds`. The engine fails to start
 *                  otherwise.
 *   - "private-key-literal": `tls.serverPrivateKey` is written into the capability instead of being
 *                  read from a binding.
 *   - "literal-pem": a `tls.serverCertificate` or `tls.serverPrivateKey` written without any
 *                  Mustache tag holds the PEM block the engine reads, or the engine fails to
 *                  start: a BEGIN CERTIFICATE block for the certificate, an unencrypted PKCS#8
 *                  BEGIN PRIVATE KEY block (and no PKCS#1, SEC1, DSA, OpenSSH or encrypted key)
 *                  for the key. Same checks as ServerTls.parseCertificates and parsePrivateKey,
 *                  short of decoding the Base64.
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

// Any Mustache tag: the engine renders the value from the bindings, so it is checked at startup.
const MUSTACHE_TAG = /\{\{[\s\S]*?\}\}/;

// The PEM markers, built from parts so that secret scanners do not take this file for a key.
const DASHES = "-----";
const pemMarker = (edge, label) => DASHES + edge + " " + label + DASHES;
const CERTIFICATE_BEGIN = pemMarker("BEGIN", "CERTIFICATE");

// ServerTls.OTHER_KEY and ServerTls.PRIVATE_KEY. Java's \s is [ \t\n\x0B\f\r], narrower than
// JavaScript's, so it is spelled out.
const OTHER_KEY = new RegExp(
  DASHES + "BEGIN ((RSA |EC |DSA |OPENSSH |ENCRYPTED )PRIVATE KEY)" + DASHES);
const PKCS8_KEY = new RegExp(pemMarker("BEGIN", "PRIVATE KEY")
  + "[A-Za-z0-9+/= \\t\\n\\x0B\\f\\r]+" + pemMarker("END", "PRIVATE KEY"));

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
    } else if (check === "literal-pem") {
      results.push(...checkLiteralPem(adapter, path));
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
  for (const field of ["serverCertificate", "serverPrivateKey", "clientCertificateAuthorities"]) {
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

function checkLiteralPem(adapter, path) {
  const tls = adapter.tls;
  if (!tls || typeof tls !== "object") {
    return [];
  }
  const results = [];
  const certificate = tls.serverCertificate;
  if (typeof certificate === "string" && !MUSTACHE_TAG.test(certificate)
      && !certificate.includes(CERTIFICATE_BEGIN)) {
    results.push({
      message: "tls.serverCertificate of the " + label(adapter) + " is written into the"
        + " capability but holds no PEM certificate (BEGIN CERTIFICATE), so the engine"
        + " refuses to start. Write the PEM chain, leaf first, or reference a binding key such"
        + " as TLS_CERTIFICATE in double braces.",
      path: [...path, "tls", "serverCertificate"],
    });
  }
  const authorities = tls.clientCertificateAuthorities;
  if (typeof authorities === "string" && !MUSTACHE_TAG.test(authorities)
      && !authorities.includes(CERTIFICATE_BEGIN)) {
    results.push({
      message: "tls.clientCertificateAuthorities of the " + label(adapter) + " is written into"
        + " the capability but holds no PEM certificate (BEGIN CERTIFICATE), so the engine"
        + " refuses to start. Write the PEM bundle of the authorities, or reference a binding"
        + " key such as CLIENT_CA_BUNDLE in double braces.",
      path: [...path, "tls", "clientCertificateAuthorities"],
    });
  }
  const key = tls.serverPrivateKey;
  if (typeof key === "string" && !MUSTACHE_TAG.test(key)) {
    const other = key.match(OTHER_KEY);
    let problem = null;
    if (other) {
      problem = "is a PEM " + other[1] + ", which the engine does not read. Convert it to an"
        + " unencrypted PKCS#8 key (BEGIN PRIVATE KEY), with openssl pkcs8 -topk8 -nocrypt for"
        + " one";
    } else if (!PKCS8_KEY.test(key)) {
      problem = "holds no PEM PKCS#8 key (BEGIN PRIVATE KEY), so the engine refuses to start."
        + " Reference a binding key instead, such as TLS_PRIVATE_KEY in double braces";
    }
    if (problem) {
      results.push({
        message: "tls.serverPrivateKey of the " + label(adapter) + " is written into the"
          + " capability and " + problem + ".",
        path: [...path, "tls", "serverPrivateKey"],
      });
    }
  }
  return results;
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
