/**
 * Polychro custom function: consumed-oauth2
 *
 * Cross-field rules of the `oauth2` authentication of a consumed HTTP or MCP adapter (#1217). The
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
 * - `token-endpoint`: `tokenEndpoint` is required on a consumed HTTP adapter, which has no
 *   Protected Resource Metadata to discover it from, and `resource` is for a consumed MCP adapter
 *   only.
 */
const RESERVED_PARAMETERS = [
  "grant_type", "client_id", "client_secret", "client_assertion", "client_assertion_type",
  "scope", "refresh_token",
];

export default function consumedOAuth2(document, options) {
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
      if (!entry || typeof entry !== "object" || (entry.type !== "http" && entry.type !== "mcp")) {
        return;
      }
      const authentication = entry.authentication;
      if (authentication && typeof authentication === "object" && authentication.type === "oauth2") {
        results.push(...checkAdapter(entry.type, authentication,
          [...basePath, index, "authentication"], check));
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

function checkAdapter(adapterType, authentication, path, check) {
  switch (check) {
    case "client-authentication":
      return checkClientAuthentication(authentication, path);
    case "reserved-parameters":
      return checkReservedParameters(adapterType, authentication, path);
    case "token-endpoint":
      return checkTokenEndpoint(adapterType, authentication, path);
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
  if (adapterType === "http") {
    const results = [];
    if (!has(authentication, "tokenEndpoint")) {
      results.push({
        message: "A consumed HTTP adapter needs a 'tokenEndpoint': only a consumed MCP adapter "
          + "can discover it.",
        path,
      });
    }
    if (has(authentication, "resource")) {
      results.push({
        message: "'resource' is for a consumed MCP adapter. On a consumed HTTP adapter, send "
          + "'resource' or 'audience' through 'tokenRequestParameters'.",
        path: [...path, "resource"],
      });
    }
    return results;
  }
  return [];
}
