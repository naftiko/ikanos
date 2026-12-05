/**
 * Polychro custom function: consumed-oauth2
 *
 * Cross-field rules of the `oauth2` authentication of a consumed HTTP, MCP, gRPC, GraphQL or Smithy
 * adapter (#1217, #1295). The
 * schema keeps the types, enums, patterns and `required` of the fields; the rules that tie fields
 * together live here, as for the other cross-object checks. Run on the whole document
 * (`given: "$"`) and builds each result path itself, like the other functions here, since Polychro
 * passes no context. Selected by `functionOptions.check`:
 *
 * - `client-authentication`: the fields each `clientAuthentication` method needs and refuses:
 *   `clientSecretBasic` and `clientSecretPost` need `clientSecret` and take no `privateKey`;
 *   `privateKeyJwt` needs `privateKey` and takes no `clientSecret`; `none` is for the
 *   `refreshToken` grant only and takes neither; with the method left out, exactly one of
 *   `clientSecret` and `privateKey` is given. The `refreshToken` field goes with the
 *   `refreshToken` grant and only with it.
 * - `reserved-parameters`: `tokenRequestParameters` never names a form field the grant or the client
 *   authentication sends itself, nor `resource` on a consumed MCP adapter (which has `resource`).
 * - `token-endpoint`: `tokenEndpoint` is required on every consumed adapter but MCP, which have no
 *   Protected Resource Metadata to discover it from, and `resource` is for a consumed MCP adapter
 *   only. A consumed MCP adapter that leaves `tokenEndpoint` out needs an `issuer`: the credentials
 *   belong to one authorization server, and the server's own metadata does not choose it.
 * - `loopback-discovery`: `allowLoopbackHttpDiscovery` (#1337) is for a consumed MCP adapter that
 *   discovers its token endpoint (no `tokenEndpoint`) and whose `endpoint` is itself on the
 *   loopback interface (`localhost`, `127.0.0.0/8`, `[::1]`); an `http://` `issuer` needs the flag
 *   (the schema already limits it to a loopback host). An `endpoint` taken whole from a binding is
 *   checked by the engine when the capability loads.
 * - `binds-reference`: every variable of the `oauth2` fields must be a key of `capability.binds`,
 *   written bare or with its namespace. The token is shared by every caller of the adapter, so
 *   the fields render from the bindings only, never from a call parameter or a caller's claim
 *   (`auth.claims.sub`); the engine refuses to load a capability otherwise.
 */
/** The consumed types that take `oauth2`, with the name their messages give them. */
const ADAPTER_LABELS = {
  http: "HTTP", mcp: "MCP", grpc: "gRPC", graphql: "GraphQL", smithy: "Smithy",
};

const RESERVED_PARAMETERS = [
  "grant_type", "client_id", "client_secret", "client_assertion", "client_assertion_type",
  "scope", "refresh_token",
];

export default function consumedOAuth2(document, options) {
  if (!document || typeof document !== "object") {
    return;
  }
  const check = options && options.check;
  const bindings = collectBindings(document);
  const results = [];
  const scan = (consumes, basePath) => {
    if (!Array.isArray(consumes)) {
      return;
    }
    consumes.forEach((entry, index) => {
      if (!entry || typeof entry !== "object"
          || !Object.prototype.hasOwnProperty.call(ADAPTER_LABELS, entry.type)) {
        return;
      }
      const authentication = entry.authentication;
      if (authentication && typeof authentication === "object" && authentication.type === "oauth2") {
        results.push(...checkAdapter(entry, authentication,
          [...basePath, index, "authentication"], check, bindings));
      }
    });
  };
  scan(document.capability && document.capability.consumes, ["capability", "consumes"]);
  scan(document.consumes, ["consumes"]);
  return results;
}

function has(authentication, field) {
  return authentication[field] !== undefined && authentication[field] !== null;
}

function checkAdapter(entry, authentication, path, check, bindings) {
  const adapterType = entry.type;
  switch (check) {
    case "client-authentication":
      return checkClientAuthentication(authentication, path);
    case "reserved-parameters":
      return checkReservedParameters(adapterType, authentication, path);
    case "token-endpoint":
      return checkTokenEndpoint(adapterType, authentication, path);
    case "loopback-discovery":
      return checkLoopbackDiscovery(adapterType, entry, authentication, path);
    case "binds-reference":
      return checkBindsReference(authentication, path, bindings);
    default:
      return [];
  }
}

function checkClientAuthentication(authentication, path) {
  const results = [];
  const fail = (message, field) => results.push({
    message,
    path: field ? [...path, field] : path,
  });
  const method = authentication.clientAuthentication;
  const secret = has(authentication, "clientSecret");
  const key = has(authentication, "privateKey");

  if (method === "clientSecretBasic" || method === "clientSecretPost") {
    if (!secret) {
      fail("'clientAuthentication: " + method + "' needs a 'clientSecret'.");
    }
    if (key) {
      fail("'privateKey' goes with 'clientAuthentication: privateKeyJwt', not '" + method + "'.",
        "privateKey");
    }
  } else if (method === "privateKeyJwt") {
    if (!key) {
      fail("'clientAuthentication: privateKeyJwt' needs a 'privateKey'.");
    }
    if (secret) {
      fail("'clientSecret' goes with 'clientSecretBasic' or 'clientSecretPost', not "
        + "'privateKeyJwt'.", "clientSecret");
    }
  } else if (method === "none") {
    if (authentication.grant !== "refreshToken") {
      fail("'clientAuthentication: none' is for a public client using the 'refreshToken' grant.",
        "clientAuthentication");
    }
    if (secret || key) {
      fail("'clientAuthentication: none' sends only the 'clientId': remove 'clientSecret' and "
        + "'privateKey'.");
    }
  } else if (method === undefined && secret === key) {
    fail("Give exactly one of 'clientSecret' and 'privateKey', or state "
      + "'clientAuthentication'.");
  }

  const refresh = authentication.grant === "refreshToken";
  if (refresh && !has(authentication, "refreshToken")) {
    fail("'grant: refreshToken' needs a 'refreshToken'.");
  } else if (!refresh && has(authentication, "refreshToken")) {
    fail("'refreshToken' goes with 'grant: refreshToken'.", "refreshToken");
  }
  return results;
}

function checkReservedParameters(adapterType, authentication, path) {
  const parameters = authentication.tokenRequestParameters;
  if (!parameters || typeof parameters !== "object" || Array.isArray(parameters)) {
    return [];
  }
  const reserved = adapterType === "mcp" ? [...RESERVED_PARAMETERS, "resource"] : RESERVED_PARAMETERS;
  return Object.keys(parameters).filter((name) => reserved.includes(name)).map((name) => ({
    message: "'tokenRequestParameters." + name + "' is sent by the engine itself"
      + (name === "resource" ? " from the 'resource' field" : "") + ": remove it.",
    path: [...path, "tokenRequestParameters", name],
  }));
}

function checkTokenEndpoint(adapterType, authentication, path) {
  if (adapterType !== "mcp") {
    const label = ADAPTER_LABELS[adapterType];
    const results = [];
    if (!has(authentication, "tokenEndpoint")) {
      results.push({
        message: "A consumed " + label + " adapter needs a 'tokenEndpoint': only a consumed MCP "
          + "adapter can discover it.",
        path,
      });
    }
    if (has(authentication, "issuer")) {
      results.push({
        message: "'issuer' is for a consumed MCP adapter, which discovers its token endpoint.",
        path: [...path, "issuer"],
      });
    }
    if (has(authentication, "resource")) {
      results.push({
        message: "'resource' is for a consumed MCP adapter. On a consumed " + label
          + " adapter, send 'resource' or 'audience' through 'tokenRequestParameters'.",
        path: [...path, "resource"],
      });
    }
    return results;
  }
  if (!has(authentication, "tokenEndpoint") && !has(authentication, "issuer")) {
    return [{
      message: "A consumed MCP adapter that leaves 'tokenEndpoint' out needs an 'issuer': the "
        + "authorization server its credentials belong to.",
      path,
    }];
  }
  return [];
}

// The host of a loopback URI, as the engine reads it (SecureUris.isLoopback): the whole host, after
// any userinfo, so http://localhost:pw@evil.com/ and http://localhost.evil.com/ are not loopback.
const LOOPBACK_URI =
  /^https?:\/\/(localhost|127\.(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])\.(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])\.(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])|\[::1\]|\[0:0:0:0:0:0:0:1\])(:[0-9]+)?(\/|$)/i;
const WHOLE_BINDING = /^\{\{[A-Za-z0-9_.-]+\}\}$/;

function checkLoopbackDiscovery(adapterType, entry, authentication, path) {
  const results = [];
  const flag = authentication.allowLoopbackHttpDiscovery;
  const issuer = authentication.issuer;
  if (adapterType === "http") {
    if (flag !== undefined && flag !== null) {
      results.push({
        message: "'allowLoopbackHttpDiscovery' is for a consumed MCP adapter, which discovers its "
          + "token endpoint.",
        path: [...path, "allowLoopbackHttpDiscovery"],
      });
    }
    return results;
  }
  if (flag === true) {
    if (has(authentication, "tokenEndpoint")) {
      results.push({
        message: "'allowLoopbackHttpDiscovery' only applies to a discovered token endpoint: leave "
          + "out 'tokenEndpoint', or the flag.",
        path: [...path, "allowLoopbackHttpDiscovery"],
      });
    }
    const endpoint = entry.endpoint;
    if (typeof endpoint === "string" && !WHOLE_BINDING.test(endpoint)
        && !LOOPBACK_URI.test(endpoint)) {
      results.push({
        message: "'allowLoopbackHttpDiscovery' is only for an 'endpoint' on the loopback "
          + "interface (localhost, 127.0.0.0/8, [::1]): an upstream reached over the network must "
          + "never steer the token request to a loopback listener.",
        path: [...path, "allowLoopbackHttpDiscovery"],
      });
    }
  } else if (typeof issuer === "string" && /^http:\/\//i.test(issuer)) {
    results.push({
      message: "An 'http://' 'issuer' needs 'allowLoopbackHttpDiscovery: true': discovery follows "
        + "https:// only otherwise.",
      path: [...path, "issuer"],
    });
  }
  return results;
}

const VARIABLE = /\{\{\s*([A-Za-z0-9_][A-Za-z0-9_.-]*)\s*\}\}/g;
const BINDS_FIELDS = [
  "tokenEndpoint", "issuer", "clientId", "clientSecret", "privateKey", "refreshToken", "keyId",
  "assertionAudience",
];

function checkBindsReference(authentication, path, bindings) {
  const results = [];
  const check = (value, field) => {
    if (typeof value !== "string") {
      return;
    }
    for (const match of value.matchAll(VARIABLE)) {
      const reference = match[1];
      if (!isBound(reference, bindings)) {
        results.push({
          message: "'" + field + "' uses the variable '" + reference + "', which no key of "
            + "'capability.binds' gives: an oauth2 credential renders from bindings only, never "
            + "from a call parameter or a caller's claim.",
          path: [...path, ...fieldPath(field)],
        });
      }
    }
  };
  BINDS_FIELDS.forEach((field) => check(authentication[field], field));
  const parameters = authentication.tokenRequestParameters;
  if (parameters && typeof parameters === "object" && !Array.isArray(parameters)) {
    Object.keys(parameters).forEach((name) => check(parameters[name],
      "tokenRequestParameters." + name));
  }
  return results;
}

function fieldPath(field) {
  return field.split(".");
}

function isBound(reference, bindings) {
  const dot = reference.indexOf(".");
  if (dot < 0) {
    return bindings.allKeys.has(reference);
  }
  const keys = bindings.byNamespace.get(reference.substring(0, dot));
  return keys !== undefined && keys.has(reference.substring(dot + 1));
}

function collectBindings(document) {
  const bindings = { byNamespace: new Map(), allKeys: new Set() };
  const add = (binds) => {
    if (!Array.isArray(binds)) {
      return;
    }
    for (const bind of binds) {
      if (!bind || typeof bind !== "object" || typeof bind.namespace !== "string") {
        continue;
      }
      const keys = bindings.byNamespace.get(bind.namespace) || new Set();
      if (bind.keys && typeof bind.keys === "object") {
        for (const key of Object.keys(bind.keys)) {
          keys.add(key);
          bindings.allKeys.add(key);
        }
      }
      bindings.byNamespace.set(bind.namespace, keys);
    }
  };
  add(document.binds);
  if (document.capability && typeof document.capability === "object") {
    add(document.capability.binds);
  }
  return bindings;
}
