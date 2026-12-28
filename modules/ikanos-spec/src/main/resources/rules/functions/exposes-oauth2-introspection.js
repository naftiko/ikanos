/**
 * Polychro rule function: exposes-oauth2-introspection
 *
 * Checks the `introspection` block of an exposed `oauth2` authentication against its
 * `tokenValidation` (issue #1444). `options.check` selects the check:
 *
 *   - "required": `tokenValidation: introspection` without an `introspection` block. The engine
 *                 has no credentials to call the introspection endpoint with, and refuses to
 *                 start. The schema requires `clientId` and `clientSecret` inside the block.
 *   - "unused":   an `introspection` block on an authentication that validates tokens against
 *                 the JWKS (`tokenValidation` left out or `jwks`): the engine ignores it.
 *
 * Adapters are read from `capability.exposes` and from the root `exposes` of a shared section
 * document.
 */
export default function exposesOAuth2Introspection(targetVal, options) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const check = options && options.check;
  const results = [];
  for (const { authentication, path } of oauth2Authentications(targetVal)) {
    const introspection = authentication.tokenValidation === "introspection";
    if (check === "required" && introspection && !authentication.introspection) {
      results.push({
        message: "'tokenValidation: introspection' needs an 'introspection' block with the"
          + " 'clientId' and 'clientSecret' the engine calls the introspection endpoint with.",
        path,
      });
    } else if (check === "unused" && !introspection && authentication.introspection) {
      results.push({
        message: "'introspection' is ignored unless 'tokenValidation' is 'introspection':"
          + " tokens are validated against the authorization server's JWKS.",
        path: [...path, "introspection"],
      });
    }
  }
  return results;
}

function oauth2Authentications(doc) {
  const result = [];
  const collect = (exposes, prefix) => {
    if (!Array.isArray(exposes)) {
      return;
    }
    exposes.forEach((adapter, index) => {
      const authentication = adapter && typeof adapter === "object"
        ? adapter.authentication : undefined;
      if (authentication && typeof authentication === "object"
          && authentication.type === "oauth2") {
        result.push({ authentication, path: [...prefix, index, "authentication"] });
      }
    });
  };
  if (doc.capability && typeof doc.capability === "object") {
    collect(doc.capability.exposes, ["capability", "exposes"]);
  }
  collect(doc.exposes, ["exposes"]);
  return result;
}
