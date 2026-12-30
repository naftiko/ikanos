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
 *   `refreshToken` and `authorizationCode` grants only and takes neither; with the method left out,
 *   exactly one of `clientSecret` and `privateKey` is given, or neither with `authorizationCode`.
 *   The `refreshToken` field goes with the
 *   `refreshToken` grant and only with it.
 * - `reserved-parameters`: `tokenRequestParameters` never names a form field the grant or the client
 *   authentication sends itself, nor `resource` on a consumed MCP adapter (which has `resource`);
 *   the same for `authorizationRequestParameters` and what `ikanos auth login` sends.
 * - `token-endpoint`: `tokenEndpoint` is required on every consumed adapter but MCP, which have no
 *   Protected Resource Metadata to discover it from, and `resource` is for a consumed MCP adapter
 *   only. A consumed MCP adapter that leaves `tokenEndpoint` out needs an `issuer`: the credentials
 *   belong to one authorization server, and the server's own metadata does not choose it.
 * - `login`: the fields of the `authorizationCode` grant (#1336). It needs `login` and refuses the
 *   others' `refreshToken`; the fields only `ikanos auth login` reads go with this grant.
 *   `authorizationEndpoint` and `tokenEndpoint` are declared together, with a `clientId`; only a
 *   consumed MCP adapter may leave them out, and may then leave out the `clientId` too, which
 *   `clientMetadataUrl` and `registration` are for. A `clientId` belongs to one `issuer`, and a
 *   `clientSecret`, `privateKey` or `clientAuthentication` to a declared `clientId`.
 * - `identity-provider`: `grant: jwtBearer` (#1611) is for a consumed MCP adapter and needs `issuer`,
 *   `login` and `identityProvider`, another server than the `issuer`, whose client follows the
 *   `client-authentication` rules; `identityProvider` goes with this grant only.
 * - `token-exchange`: `propagation: exchange` (#1631) trades each caller's token for one of the API,
 *   so it takes no `grant`, nor what only a grant uses, and authenticates the client; `tokenExchange`
 *   goes with it only, and its Entra ID protocol names the API by `scopes` alone. A consumed MCP
 *   adapter needs `protocolVersion: modern` and `discovery: off`, whose connection is per caller.
 * - `tool-scopes`: the `scopes` of a consumed MCP tool (#1611) are requested with an `oauth2`
 *   `authentication`, and never with `grant: refreshToken`, which cannot ask for more.
 * - `lazy`: `lazy: true` (#1611) is for the adapters whose API answers `401` over HTTP: not gRPC,
 *   nor GraphQL.
 * - `loopback-discovery`: `allowLoopbackHttpDiscovery` (#1337) is for a consumed MCP adapter that
 *   discovers its token endpoint (no `tokenEndpoint`) and whose `endpoint` is itself on the
 *   loopback interface (`localhost`, `127.0.0.0/8`, `[::1]`); an `http://` `issuer` needs the flag
 *   (the schema already limits it to a loopback host). An `endpoint` taken whole from a binding is
 *   checked by the engine when the capability loads.
 * - `binds-reference`: every variable of the `oauth2` fields must be a key of `capability.binds`,
 *   written bare or with its namespace. The credential is the same for every caller, so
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

/** What the exchange of an authorization code sends too. */
const RESERVED_CODE_PARAMETERS = ["code", "code_verifier", "redirect_uri"];

/** What the exchange of a caller's token sends too, or `tokenExchange` has a field for. */
const RESERVED_EXCHANGE_PARAMETERS = [
  "subject_token", "subject_token_type", "actor_token", "actor_token_type", "requested_token_type",
  "requested_token_use", "assertion", "audience", "resource",
];

/** What `ikanos auth login` puts in the authorization request itself, or must never be set. */
const RESERVED_AUTHORIZATION_PARAMETERS = [
  "response_type", "response_mode", "client_id", "client_secret", "redirect_uri", "scope", "state",
  "code_challenge", "code_challenge_method", "request", "request_uri",
];

/** The fields of `identityProvider` that render from the bindings. */
const PROVIDER_FIELDS = [
  "issuer", "authorizationEndpoint", "tokenEndpoint", "clientId", "clientSecret", "privateKey",
  "keyId", "assertionAudience",
];

/** The fields only `grant: authorizationCode` takes, but `login`, which `jwtBearer` takes too. */
const LOGIN_FIELDS = [
  "login", "authorizationEndpoint", "clientMetadataUrl", "registration",
  "authorizationRequestParameters",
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
      if (check === "tool-scopes" && entry.type === "mcp") {
        results.push(...checkToolScopes(entry, [...basePath, index]));
      }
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
    case "login":
      return checkLogin(adapterType, authentication, path);
    case "identity-provider":
      return checkIdentityProvider(adapterType, authentication, path);
    case "token-exchange":
      return checkTokenExchange(entry, authentication, path);
    case "lazy":
      return authentication.lazy === true && (adapterType === "grpc" || adapterType === "graphql")
        ? [{
          message: "'lazy' is for a consumed HTTP, MCP or Smithy adapter, whose API answers 401 to "
            + "a call without a credential.",
          path: [...path, "lazy"],
        }] : [];
    case "loopback-discovery":
      return checkLoopbackDiscovery(adapterType, entry, authentication, path);
    case "binds-reference":
      return checkBindsReference(authentication, path, bindings);
    default:
      return [];
  }
}

function checkToolScopes(entry, path) {
  const tools = entry.tools && typeof entry.tools === "object" ? entry.tools : {};
  const authentication = entry.authentication || {};
  const reason = authentication.type !== "oauth2"
    ? "need an 'oauth2' 'authentication' to request them."
    : authentication.grant === "refreshToken"
      ? "cannot be requested with 'grant: refreshToken', whose token carries only the scopes the "
        + "user granted: list them in 'authentication.scopes'."
      : null;
  return reason === null ? [] : Object.keys(tools)
    .filter((name) => tools[name] && typeof tools[name] === "object" && has(tools[name], "scopes"))
    .map((name) => ({
      message: "The 'scopes' of tool '" + name + "' " + reason,
      path: [...path, "tools", name, "scopes"],
    }));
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
    if (!["refreshToken", "authorizationCode", "jwtBearer"].includes(authentication.grant)) {
      fail("'clientAuthentication: none' is for a public client using the 'refreshToken', "
        + "'authorizationCode' or 'jwtBearer' grant.", "clientAuthentication");
    }
    if (secret || key) {
      fail("'clientAuthentication: none' sends only the 'clientId': remove 'clientSecret' and "
        + "'privateKey'.");
    }
  } else if (method === undefined && secret === key
      && (secret || authentication.grant !== "authorizationCode")) {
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
  const login = authentication.grant === "authorizationCode";
  const exchange = authentication.propagation === "exchange" ? RESERVED_EXCHANGE_PARAMETERS : [];
  const resource = adapterType === "mcp" ? ["resource"] : [];
  return [
    ...reservedIn(authentication, "tokenRequestParameters", "the engine", path,
      [...RESERVED_PARAMETERS, ...(login ? RESERVED_CODE_PARAMETERS : []),
        ...(authentication.grant === "jwtBearer" ? ["assertion"] : []), ...exchange,
        ...resource]),
    ...reservedIn(authentication, "authorizationRequestParameters", "'ikanos auth login'", path,
      [...RESERVED_AUTHORIZATION_PARAMETERS, ...resource]),
  ];
}

function reservedIn(authentication, field, sender, path, reserved) {
  const parameters = authentication[field];
  if (!parameters || typeof parameters !== "object" || Array.isArray(parameters)) {
    return [];
  }
  return Object.keys(parameters).filter((name) => reserved.includes(name)).map((name) => ({
    message: "'" + field + "." + name + "' is sent by " + sender + " itself"
      + (name === "resource" || name === "audience" ? " from the '" + name + "' field" : "") + ": remove it.",
    path: [...path, field, name],
  }));
}

function checkLogin(adapterType, authentication, path) {
  const results = [];
  const fail = (message, field) => results.push({
    message,
    path: field ? [...path, field] : path,
  });
  if (authentication.grant !== "authorizationCode") {
    LOGIN_FIELDS.filter((field) => has(authentication, field)
      && !(field === "login" && authentication.grant === "jwtBearer")).forEach((field) =>
      fail("'" + field + "' goes with 'grant: authorizationCode'.", field));
    return results;
  }
  if (!has(authentication, "login")) {
    fail("'grant: authorizationCode' needs a 'login': the binds reference where "
      + "'ikanos auth login' keeps what it obtained.");
  }
  const endpoint = has(authentication, "authorizationEndpoint");
  const declared = endpoint || has(authentication, "tokenEndpoint") || adapterType !== "mcp";
  if (declared) {
    if (!endpoint) {
      fail("'grant: authorizationCode' needs an 'authorizationEndpoint' beside 'tokenEndpoint'"
        + (adapterType === "mcp" ? ", or neither, to have both discovered." : "."));
    } else if (!has(authentication, "tokenEndpoint") && adapterType === "mcp") {
      // Reported by the token-endpoint check on the other adapters
      fail("'authorizationEndpoint' goes with a 'tokenEndpoint': declare both, or neither, to have "
        + "both discovered.", "authorizationEndpoint");
    }
    if (!has(authentication, "clientId")) {
      fail("'grant: authorizationCode' with declared endpoints needs a 'clientId': another way to "
        + "get one needs the authorization server's metadata, which only a consumed MCP adapter "
        + "discovers.");
    }
    ["clientMetadataUrl", "registration"].filter((field) => has(authentication, field))
      .forEach((field) => fail("'" + field + "' is for a consumed MCP adapter that discovers its "
        + "authorization server.", field));
  }
  if ((declared || has(authentication, "clientId")) && !has(authentication, "issuer")) {
    fail("'grant: authorizationCode' needs an 'issuer' here: the authorization server the "
      + "'clientId' belongs to, compared with the 'iss' of its answers.");
  }
  if (!has(authentication, "clientId")) {
    ["clientSecret", "privateKey", "clientAuthentication"]
      .filter((field) => has(authentication, field))
      .forEach((field) => fail("'" + field + "' goes with a declared 'clientId': 'ikanos auth "
        + "login' keeps the credentials of a client it registers in 'login'.", field));
  }
  return results;
}

function checkIdentityProvider(adapterType, authentication, path) {
  const results = [];
  const fail = (message, field) => results.push({
    message,
    path: field ? [...path, field] : path,
  });
  const provider = authentication.identityProvider;
  if (authentication.grant !== "jwtBearer") {
    if (has(authentication, "identityProvider")) {
      fail("'identityProvider' goes with 'grant: jwtBearer'.", "identityProvider");
    }
    return results;
  }
  if (adapterType !== "mcp") {
    fail("'grant: jwtBearer' is for a consumed MCP adapter.", "grant");
    return results;
  }
  ["issuer", "login", "identityProvider"].filter((field) => !has(authentication, field))
    .forEach((field) => fail("'grant: jwtBearer' needs '" + field + "'."));
  if (!provider || typeof provider !== "object") {
    return results;
  }
  if (has(provider, "issuer") && provider.issuer === authentication.issuer) {
    fail("The 'issuer' of 'identityProvider' is the MCP authorization server's: with one server "
      + "for both, use 'grant: authorizationCode'.", "identityProvider");
  }
  const at = [...path, "identityProvider"];
  return [...results, ...checkClientAuthentication(
    { ...provider, grant: "authorizationCode" }, at)];
}

function checkTokenExchange(entry, authentication, path) {
  const results = [];
  const fail = (message, field) => results.push({
    message,
    path: field ? [...path, ...fieldPath(field)] : path,
  });
  const exchange = authentication.tokenExchange;
  if (authentication.propagation !== "exchange") {
    if (has(authentication, "tokenExchange")) {
      fail("'tokenExchange' goes with 'propagation: exchange'.", "tokenExchange");
    }
    return results;
  }
  if (has(authentication, "grant")) {
    fail("'propagation: exchange' takes no 'grant': the exchange of the caller's token is the "
      + "grant.", "grant");
  }
  if (entry.type === "mcp") {
    const discovery = entry.discovery && typeof entry.discovery === "object"
      ? entry.discovery.mode : entry.discovery;
    if (entry.protocolVersion !== "modern") {
      fail("'propagation: exchange' needs 'protocolVersion: modern' on a consumed MCP adapter: the "
        + "session of an earlier revision is shared by the callers.", "propagation");
    }
    if (discovery !== "off" && discovery !== false) {
      fail("'propagation: exchange' needs 'discovery: off' on a consumed MCP adapter: there is no "
        + "caller at start-up to verify the tools for.", "propagation");
    }
  }
  const entra = exchange && typeof exchange === "object"
    && exchange.protocol === "entraOnBehalfOf";
  if (entra) {
    if (!Array.isArray(authentication.scopes) || authentication.scopes.length === 0) {
      fail("'tokenExchange.protocol: entraOnBehalfOf' needs 'scopes', which name the API, such as "
        + "'api://crm/.default'.");
    }
    ["audience", "resource", "requestedTokenType"].filter((field) => has(exchange, field))
      .forEach((field) => fail("'" + field + "' does not go with 'protocol: entraOnBehalfOf', "
        + "whose 'scopes' name the API.", "tokenExchange." + field));
    if (has(authentication, "resource")) {
      fail("'resource' does not go with 'tokenExchange.protocol: entraOnBehalfOf', whose 'scopes' "
        + "name the API.", "resource");
    }
  } else if (entry.type === "mcp" && exchange && typeof exchange === "object"
      && has(exchange, "resource")) {
    fail("On a consumed MCP adapter, the 'resource' is that of 'authentication', not of "
      + "'tokenExchange'.", "tokenExchange.resource");
  }
  return results;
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
    if (has(authentication, "issuer") && authentication.grant !== "authorizationCode") {
      results.push({
        message: "'issuer' is for a consumed MCP adapter, which discovers its token endpoint.",
        path: [...path, "issuer"],
      });
    }
    if (has(authentication, "resource")) {
      results.push({
        message: "'resource' is for a consumed MCP adapter. On a consumed " + label
          + " adapter, send 'resource' or 'audience' through "
          + (authentication.propagation === "exchange" ? "'tokenExchange'."
            : "'tokenRequestParameters'."),
        path: [...path, "resource"],
      });
    }
    return results;
  }
  // The login check says when the authorizationCode grant needs one
  if (!has(authentication, "tokenEndpoint") && !has(authentication, "issuer")
      && authentication.grant !== "authorizationCode") {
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
  } else if (typeof issuer === "string" && /^http:\/\//i.test(issuer)
      && !(["authorizationCode", "jwtBearer"].includes(authentication.grant)
        && has(authentication, "tokenEndpoint"))) {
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
  "assertionAudience", "authorizationEndpoint", "clientMetadataUrl", "login",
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
  ["tokenRequestParameters", "authorizationRequestParameters"].forEach((field) => {
    const parameters = authentication[field];
    if (parameters && typeof parameters === "object" && !Array.isArray(parameters)) {
      Object.keys(parameters).forEach((name) => check(parameters[name], field + "." + name));
    }
  });
  const exchange = authentication.tokenExchange;
  if (exchange && typeof exchange === "object") {
    ["audience", "resource"].forEach((field) => check(exchange[field], "tokenExchange." + field));
  }
  const provider = authentication.identityProvider;
  if (provider && typeof provider === "object") {
    PROVIDER_FIELDS.forEach((field) => check(provider[field], "identityProvider." + field));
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
