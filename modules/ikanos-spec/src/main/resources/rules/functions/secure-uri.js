/**
 * Polychro rule function: secure-uri
 *
 * One definition of "HTTPS, or HTTP to a loopback host, or a whole binds placeholder", shared by the
 * rules that guard a URI carrying a credential. Run on the whole document (`given: "$"`) and builds
 * each result path itself, like the other functions here. Selected by `functionOptions.check`:
 *
 * - `mcp-endpoint`: the `endpoint` of a consumed MCP adapter (`ikanos-mcp-consumes-endpoint-https`);
 * - `oauth2-token-endpoint`: the `tokenEndpoint` of the consumed `oauth2` authentication of an
 *   adapter (`ikanos-consumed-oauth2-token-endpoint-https`);
 * - `oauth2-introspection-endpoint`: the `introspection.endpoint` of the exposed `oauth2`
 *   authentication of an adapter (`ikanos-oauth2-introspection-endpoint-https`).
 *
 * The loopback host must be the whole authority: a userinfo such as `http://localhost:x@evil.com/`
 * names `evil.com` and is refused. A value taken whole from a binding (`{{MCP_URL}}`) cannot be
 * checked at lint time, and the engine checks it when the capability loads.
 */
// The loopback hosts the engine accepts (SecureUris.isLoopbackHost): localhost, an IPv4 literal in
// 127.0.0.0/8, [::1] or its expanded form.
const SECURE_URI =
  /^(https:\/\/|http:\/\/(localhost|127\.(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])\.(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])\.(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])|\[::1\]|\[0:0:0:0:0:0:0:1\])(:[0-9]+)?(\/|$)|\{\{[A-Za-z0-9_.-]+\}\}$)/;

export default function secureUri(document, options) {
  if (!document || typeof document !== "object") {
    return;
  }
  const check = options && options.check;
  const results = [];
  const scan = (consumes, basePath) => {
    if (!Array.isArray(consumes)) {
      return;
    }
    consumes.forEach((entry, index) => {
      if (!entry || typeof entry !== "object") {
        return;
      }
      const at = [...basePath, index];
      if (check === "mcp-endpoint" && entry.type === "mcp") {
        verify(entry.endpoint, [...at, "endpoint"], "A consumed MCP 'endpoint'", results);
      } else if (check === "oauth2-token-endpoint") {
        const authentication = entry.authentication;
        if (authentication && typeof authentication === "object"
            && authentication.type === "oauth2") {
          verify(authentication.tokenEndpoint, [...at, "authentication", "tokenEndpoint"],
            "A consumed oauth2 'tokenEndpoint'", results);
        }
      }
    });
  };
  if (check === "oauth2-introspection-endpoint") {
    scanExposes(document.exposes, ["exposes"], results);
    scanExposes(document.capability && document.capability.exposes, ["capability", "exposes"],
      results);
    return results;
  }
  scan(document.consumes, ["consumes"]);
  scan(document.capability && document.capability.consumes, ["capability", "consumes"]);
  return results;
}

function scanExposes(exposes, basePath, results) {
  if (!Array.isArray(exposes)) {
    return;
  }
  exposes.forEach((entry, index) => {
    const authentication = entry && typeof entry === "object" ? entry.authentication : undefined;
    const introspection = authentication && typeof authentication === "object"
      && authentication.type === "oauth2" ? authentication.introspection : undefined;
    if (introspection && typeof introspection === "object") {
      verify(introspection.endpoint,
        [...basePath, index, "authentication", "introspection", "endpoint"],
        "An oauth2 introspection 'endpoint'", results);
    }
  });
}

function verify(value, path, what, results) {
  if (typeof value === "string" && !SECURE_URI.test(value)) {
    results.push({
      message: what + " must use https:// unless it targets localhost.",
      path,
    });
  }
}
