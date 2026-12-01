/**
 * Spectral custom function: grpc-consumed-endpoint
 *
 * Checks the `endpoint` of every `consumes: type: grpc` adapter (root `consumes` and
 * `capability.consumes`) against the refusals the engine makes when the capability loads.
 * `functionOptions.check` picks the rule:
 *
 * - `tunnel-https` (`ikanos-grpc-https-through-tunnel`): an `https://` endpoint is not
 *   reached through a `tunnel`, which only carries the plaintext `http://` hop yet.
 * - `plaintext-credential` (`ikanos-grpc-credential-plaintext`): a credential is not sent over
 *   a plaintext `http://` endpoint to a host that is neither loopback nor tunneled. What counts
 *   as a credential is what the engine counts: `authentication`, a static `Authorization`,
 *   `Proxy-Authorization` or `Cookie` header, or a static header whose value comes from a
 *   binding (`{{API_KEY}}`).
 *
 * An endpoint, or a host, taken from a binding (`{{ORDERS_HOST}}`) is skipped: its value is
 * not known at lint time, and the engine checks it when the capability loads. A declared
 * `tunnel` counts as in use, as the engine does once the tunnel type has started.
 */
const CREDENTIAL_HEADERS = ["authorization", "proxy-authorization", "cookie"];

export default function grpcConsumedEndpoint(targetVal, options) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const check = options && options.check === "plaintext-credential"
    ? checkPlaintextCredential
    : checkTunnelHttps;
  const results = [];
  scanConsumes(targetVal.consumes, ["consumes"], check, results);
  if (targetVal.capability && typeof targetVal.capability === "object") {
    scanConsumes(targetVal.capability.consumes, ["capability", "consumes"], check, results);
  }
  return results;
}

function scanConsumes(consumes, basePath, check, results) {
  if (!Array.isArray(consumes)) {
    return;
  }
  consumes.forEach((adapter, index) => {
    if (!adapter || adapter.type !== "grpc" || typeof adapter.endpoint !== "string") {
      return;
    }
    const endpoint = parseEndpoint(adapter.endpoint);
    if (endpoint) {
      check(adapter, endpoint, [...basePath, index, "endpoint"], results);
    }
  });
}

/** The scheme and host of a literal endpoint, or null when a binding hides either. */
function parseEndpoint(value) {
  const match = /^(https?):\/\/([^/?#]*)/i.exec(value.trim());
  if (!match) {
    return null;
  }
  // The host is what follows any userinfo: `http://localhost:x@evil.com` reaches evil.com.
  let authority = match[2].slice(match[2].lastIndexOf("@") + 1);
  authority = authority.startsWith("[")
    ? authority.slice(0, authority.indexOf("]") + 1)
    : authority.replace(/:[^:]*$/, "");
  return { secure: match[1].toLowerCase() === "https", host: authority.toLowerCase() };
}

function checkTunnelHttps(adapter, endpoint, path, results) {
  if (endpoint.secure && isObject(adapter.tunnel)) {
    results.push({
      message: "gRPC adapter '" + adapter.namespace + "' uses an https:// endpoint through a "
        + "tunnel, which is not supported yet: use http:// through the tunnel.",
      path,
    });
  }
}

function checkPlaintextCredential(adapter, endpoint, path, results) {
  if (endpoint.secure || isObject(adapter.tunnel) || endpoint.host.includes("{{")
      || isLoopback(endpoint.host)) {
    return;
  }
  const credential = credentialSent(adapter);
  if (credential) {
    results.push({
      message: "gRPC adapter '" + adapter.namespace + "' sends " + credential
        + " over plaintext HTTP/2 to '" + endpoint.host + "': reach it on a loopback address "
        + "or through a tunnel, or use an https:// endpoint.",
      path,
    });
  }
}

function credentialSent(adapter) {
  if (adapter.authentication) {
    return "a credential";
  }
  if (!isObject(adapter.inputParameters)) {
    return null;
  }
  for (const [name, header] of Object.entries(adapter.inputParameters)) {
    if (CREDENTIAL_HEADERS.includes(name.toLowerCase())) {
      return "the header '" + name + "'";
    }
    if (isObject(header) && typeof header.value === "string" && header.value.includes("{{")) {
      return "the header '" + name + "', whose value comes from a binding,";
    }
  }
  return null;
}

function isLoopback(host) {
  return host === "localhost" || host === "[::1]" || host === "::1"
    || /^127(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$/.test(host);
}

function isObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}
