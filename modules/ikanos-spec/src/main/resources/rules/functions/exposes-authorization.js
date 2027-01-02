/**
 * Spectral custom function: exposes-authorization
 *
 * Checks the `authorization` blocks of every exposed REST or MCP adapter (issue #999), under
 * `capability.exposes` and in a standalone `exposes` file: on the adapter, on its REST resources and
 * operations, and on its MCP tools, resources and prompts. Run on the whole document (`given: "$"`) and builds each result
 * path itself, like the other functions here, since Polychro passes no context. Selected by
 * `functionOptions.check`:
 *
 * - `oauth2`: an `authorization` with `scopes` or `claims` reads the claims of a validated OAuth 2.1
 *   token, so the adapter must use `authentication: oauth2`; an `access` alone reads none. An MCP
 *   adapter must not use the stdio transport, which carries no token, with any `authorization`.
 *   The schema checks the adapter-level `authorization`; this check covers every level. The engine
 *   refuses to start on the same problems.
 * - `anonymous`: an MCP `authorization` with an `access` needs `authentication` on the adapter,
 *   and `access: anonymous` (on the adapter, a tool, a resource or a prompt) needs
 *   `authentication.required: false`, without which every request must carry a credential
 *   (#1291). The schema refuses `access` on a REST adapter, `access: anonymous` together with
 *   `scopes` or `claims`, and `required: false` outside an MCP adapter.
 * - `scopes`: every scope an `authorization` lists must be one the adapter recognizes, in
 *   `authentication.scopes`, so Protected Resource Metadata and the OpenAPI export advertise it.
 * - `unenforced`: an `oauth2` adapter lists `scopes` but no `authorization` requires a scope or a
 *   claim (none at all, or only `access` ones). The scopes are only the ones it recognizes and are
 *   not required on any call, which an older capability may have relied on. Twin of
 *   `AccessControl.unenforcedScopesWarning` in the engine.
 * - `resource-endpoint`: an MCP adapter's `authentication.resource` path is neither the adapter's
 *   `path` nor a parent of it. Clients that follow MCP authorization, such as Claude with
 *   enterprise-managed authorization, then bind their tokens to the endpoint URL and the adapter
 *   refuses them as `Invalid audience`. Skipped without `path` or with `path: /` (mounted at the
 *   root), with an explicit `audience`, and on the stdio transport. Twin of
 *   `McpResourceIdentifier.warning` in the engine.
 * - `machine-clients`: `authentication.machineClients: true` is set on an adapter where it has no
 *   effect. It only lists the OAuth Client Credentials extension in `server/discover`, so it applies
 *   to an MCP adapter over HTTP, and to no other adapter type (`control` included) nor to stdio.
 *   Twin of `McpClientCredentialsExtension.advertisedBy` in the engine.
 * - `shared-state`: an MCP adapter with `authentication.required: false` whose `access: anonymous`
 *   tools create state: tasks (a tool whose flow declares `semantics.interaction.mode: task`, under
 *   a durability mode other than `none`), hosted download links (`files` with an authentication a
 *   client resends to a link: `bearer`, `basic`, `oauth2` or a query `apikey`) or hosted upload
 *   slots (`files.uploads.hosted: true` and a tool that takes a file, whose flow declares no
 *   `upload`). Every caller without a credential shares that state as one guest owner, its IDs
 *   acting as bearer capabilities (#1291). Flows are looked up in the document only. Twin of
 *   `GuestSharedState` in the engine.
 * - `policy`: the `policy` of an `authorization` (#1068) names, in `call`, an operation of a
 *   consumed adapter of the document (`namespace.operation`): an HTTP operation, an MCP tool or an
 *   OpenAPI operation. A namespace of another type is left to the engine, as is any namespace when
 *   the document imports consumed adapters. Its `allow` must parse: comparisons of a path from `$`
 *   with a literal, joined with `&&` and `||`. The schema refuses a `policy` on an adapter and on an
 *   MCP resource or prompt. Twin of `AuthorizationRules.validatePolicy` and
 *   `findPolicyReferenceErrors`, and of `PolicyExpression`, in the engine.
 *
 * - `policy-replaces`: an `authorization` that sets a `policy` without `scopes` or `claims`, on a
 *   REST resource (forwarded or not) or operation or an MCP tool, while the nearest broader
 *   `authorization` (the resource's, else the adapter's) requires scopes or claims. The nearest
 *   block replaces the broader one whole, so the call no longer requires them (#1068). The scopes
 *   listed in `authentication.scopes` are not counted: no call requires them, nor is a block with
 *   `access: anonymous`, which cannot list scopes or claims.
 *
 * Resources, operations and tools are read as maps keyed by name, or as lists of named entries.
 */
export default function exposesAuthorization(document, options) {
  if (!document || typeof document !== "object") {
    return;
  }
  const check = options && options.check;
  if (check === "shared-state") {
    return checkSharedState(document);
  }
  const results = [];
  // The consumed adapters a policy may call: those of the capability, unknown in an `exposes` file
  const capabilityConsumes = document.capability && typeof document.capability === "object"
    ? document.capability.consumes : undefined;
  let consumesOf = null;
  const scan = (exposes, basePath) => {
    if (!Array.isArray(exposes)) {
      return;
    }
    exposes.forEach((adapter, index) => {
      if (check === "machine-clients") {
        results.push(...checkMachineClients(adapter, [...basePath, index]));
      } else if (adapter && typeof adapter === "object"
          && (adapter.type === "rest" || adapter.type === "mcp")) {
        results.push(...checkAdapter(adapter, [...basePath, index], check, consumesOf));
      }
    });
  };
  consumesOf = Array.isArray(capabilityConsumes) ? capabilityConsumes : [];
  scan(document.capability && document.capability.exposes, ["capability", "exposes"]);
  consumesOf = null;
  scan(document.exposes, ["exposes"]);
  return results;
}

/**
 * The `policy` check of one adapter's `authorization` blocks (#1068). `consumes` is the list of the
 * capability's consumed adapters, or `null` when they are not in this document.
 */
function checkPolicies(declared, consumes) {
  const results = [];
  declared.forEach(({ where, path, authorization, names, namespace }) => {
    const policy = authorization.policy;
    if (!policy || typeof policy !== "object") {
      return;
    }
    const policyPath = [...path, "policy"];
    if (typeof policy.call === "string") {
      const problem = consumes ? policyCallProblem(policy.call, consumes) : null;
      if (problem) {
        results.push({
          message: `The 'policy' on ${where} calls '${policy.call}', ${problem}.`,
          path: [...policyPath, "call"],
        });
      }
    }
    if (policy.with && typeof policy.with === "object" && !Array.isArray(policy.with)) {
      Object.entries(policy.with).forEach(([key, value]) => {
        if (typeof value === "string" && UNSUPPORTED_TAG.test(value)) {
          results.push({
            message: `The 'policy' on ${where} uses a section, partial or delimiter tag in`
              + ` 'with.${key}': use plain '{{name}}' placeholders, which an absent input refuses.`,
            path: [...policyPath, "with", key],
          });
        }
      });
    }
    if (names && policy.with && typeof policy.with === "object" && !Array.isArray(policy.with)) {
      Object.entries(policy.with).forEach(([key, value]) => {
        if (typeof value !== "string") {
          return;
        }
        // The namespace.param form reads one input whole, as the call resolves it
        if (namespace && value.startsWith(namespace + ".")) {
          if (!names.has(value.slice(namespace.length + 1))) {
            results.push({
              message: `The 'policy' on ${where} reads '${value}' in 'with', which names no`
                + " input of the call: the policy would refuse every call.",
              path: [...policyPath, "with", key],
            });
          }
          return;
        }
        for (const match of value.matchAll(PLACEHOLDER)) {
          const name = match[1];
          if (name !== "auth" && !names.has(name)) {
            results.push({
              message: `The 'policy' on ${where} reads '{{${name}}}' in 'with', which names no`
                + " input of the call: the policy would refuse every call.",
              path: [...policyPath, "with", key],
            });
          }
        }
      });
    }
    if (typeof policy.allow === "string") {
      const reason = policyRuleError(policy.allow);
      if (reason) {
        results.push({
          message: `The 'allow' of the 'policy' on ${where} does not parse: ${reason}.`,
          path: [...policyPath, "allow"],
        });
      }
    }
  });
  return results;
}

/** Why a policy `call` names no consumed operation of the document, or `null` when it does. */
function policyCallProblem(call, consumes) {
  const dot = call.indexOf(".");
  if (dot <= 0 || dot === call.length - 1) {
    return "which is not 'namespace.operation'";
  }
  const namespace = call.substring(0, dot);
  const name = call.substring(dot + 1);
  const imports = consumes.some((consumed) => consumed && typeof consumed === "object"
    && typeof consumed.import === "string");
  const adapter = consumes.find((consumed) => consumed && typeof consumed === "object"
    && typeof consumed.import !== "string" && consumed.namespace === namespace);
  if (!adapter) {
    return imports ? null : "which names no consumed adapter";
  }
  let names = null;
  if (adapter.type === "http") {
    names = [];
    entries(adapter.resources).forEach(([, resource]) => {
      entries(resource && resource.operations).forEach(([, , operationName]) => {
        names.push(operationName);
      });
    });
  } else if (adapter.type === "mcp") {
    names = entries(adapter.tools).map(([, , toolName]) => toolName);
  } else if (adapter.type === "oas") {
    names = entries(adapter.operations).map(([, , operationName]) => operationName);
  }
  if (names === null || names.includes(name)) {
    return null;
  }
  return `whose consumed adapter '${namespace}' has no operation '${name}'`;
}

/**
 * Why a policy `allow` rule does not parse, or `null` when it does. Twin of the engine's
 * `PolicyExpression`: comparisons of a path from `$` (`.name`, `['name']`, `[0]`) with `==`, `!=`,
 * `<`, `<=`, `>` or `>=` and a literal (`true`, `false`, `null`, a number, a quoted string), joined
 * with `&&` (tighter) and `||`, grouped with parentheses. Ordering compares a number or a string.
 */
function policyRuleError(text) {
  if (text.trim() === "") {
    return "the rule is empty";
  }
  let position = 0;
  const fail = (reason) => {
    throw new Error(`${reason} (at character ${position + 1} of '${text}')`);
  };
  const atEnd = () => position >= text.length;
  const skipSpaces = () => {
    while (!atEnd() && /[ \t\r\n]/.test(text[position])) {
      position++;
    }
  };
  const consume = (token) => {
    skipSpaces();
    if (text.startsWith(token, position)) {
      position += token.length;
      return true;
    }
    return false;
  };
  const quoted = () => {
    const quote = text[position++];
    while (!atEnd()) {
      let c = text[position++];
      if (c === quote) {
        return "string";
      }
      if (c === "\\") {
        if (atEnd()) {
          break;
        }
        position++;
      }
    }
    return fail("unterminated string");
  };
  const name = () => {
    const start = position;
    while (!atEnd() && (/[A-Za-z_$]/.test(text[position])
        || (position > start && /[0-9-]/.test(text[position])))) {
      position++;
    }
    if (position === start) {
      fail("a field name must follow '.'");
    }
  };
  const bracket = () => {
    skipSpaces();
    if (!atEnd() && (text[position] === "'" || text[position] === "\"")) {
      quoted();
    } else {
      const start = position;
      while (!atEnd() && /[0-9]/.test(text[position])) {
        position++;
      }
      if (position === start) {
        fail("'[' takes a quoted field name or an array index");
      }
      // The load reads an index as a Java int
      const index = text.substring(start, position).replace(/^0+(?=\d)/, "");
      if (index.length > 10 || (index.length === 10 && index > "2147483647")) {
        fail("array index too large");
      }
    }
    if (!consume("]")) {
      fail("missing ']'");
    }
  };
  const continuesWord = (at) => at < text.length && /[A-Za-z0-9_]/.test(text[at]);
  const literal = () => {
    skipSpaces();
    if (atEnd()) {
      fail("a value must follow the operator");
    }
    const c = text[position];
    if (c === "'" || c === "\"") {
      return quoted();
    }
    for (const word of ["true", "false", "null"]) {
      if (text.startsWith(word, position) && !continuesWord(position + word.length)) {
        position += word.length;
        return word === "null" ? "null" : "boolean";
      }
    }
    const start = position;
    if (c === "-") {
      position++;
    }
    while (!atEnd() && /[0-9+\-.eE]/.test(text[position])) {
      position++;
    }
    const number = text.substring(start, position);
    if (number === "" || continuesWord(position)) {
      fail("the value must be true, false, null, a number or a quoted string");
    }
    // At most 9 exponent digits, as the load reads it
    if (!/^[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d{1,9})?$/.test(number)) {
      fail(`'${number}' is not a number`);
    }
    return "number";
  };
  const comparison = () => {
    skipSpaces();
    if (atEnd() || text[position] !== "$") {
      fail("a comparison starts with a path such as '$.allowed'");
    }
    position++;
    while (!atEnd()) {
      if (text[position] === ".") {
        position++;
        name();
      } else if (text[position] === "[") {
        position++;
        bracket();
      } else {
        break;
      }
    }
    skipSpaces();
    const operator = ["==", "!=", "<=", ">=", "<", ">"].find((op) => text.startsWith(op, position));
    if (!operator) {
      fail("the path must be compared with ==, !=, <, <=, > or >=, such as '$.allowed == true'");
    }
    position += operator.length;
    const kind = literal();
    if (operator !== "==" && operator !== "!=" && kind !== "number" && kind !== "string") {
      fail(`'${operator}' compares a number or a string`);
    }
  };
  let or = null;
  const unary = () => {
    if (consume("(")) {
      or();
      if (!consume(")")) {
        fail("missing ')'");
      }
      return;
    }
    comparison();
  };
  const and = () => {
    unary();
    while (consume("&&")) {
      unary();
    }
  };
  or = () => {
    and();
    while (consume("||")) {
      and();
    }
  };
  try {
    or();
    skipSpaces();
    if (!atEnd()) {
      fail(`unexpected '${text.substring(position)}'`);
    }
    return null;
  } catch (error) {
    return error.message;
  }
}

/** The results of one check on one adapter, whose document path is `adapterPath`. */
function checkAdapter(adapter, adapterPath, check, consumesOf) {
  const declared = collectAuthorization(adapter, adapterPath);
  const authentication = adapter.authentication;
  const isOAuth2 = authentication && authentication.type === "oauth2";

  if (check === "unenforced") {
    const scopes = isOAuth2 && authentication.scopes;
    if (Array.isArray(scopes) && scopes.length > 0
        && !declared.some(({ authorization }) => requiresClaims(authorization))) {
      return [{
        message: "'authentication.scopes' only lists the scopes this adapter recognizes: no call "
          + "requires them. Add 'authorization' to the adapter, a resource, an operation or a tool "
          + "that requires scopes or claims ('access' alone requires neither).",
        path: [...adapterPath, "authentication", "scopes"],
      }];
    }
    return [];
  }

  if (check === "resource-endpoint") {
    return checkResourceEndpoint(adapter, adapterPath);
  }

  if (check === "policy") {
    return checkPolicies(declared, consumesOf);
  }

  if (check === "policy-replaces") {
    return checkPolicyReplaces(adapter, adapterPath);
  }

  const results = [];
  if (check === "anonymous") {
    return checkAnonymous(adapter, declared);
  }
  if (check === "oauth2") {
    const stdio = adapter.type === "mcp" && adapter.transport === "stdio";
    declared.forEach(({ where, path, authorization }) => {
      if (stdio) {
        results.push({
          message: `'authorization' on ${where} cannot be enforced on the stdio transport, which `
            + "carries no access token.",
          path,
        });
      } else if (!isOAuth2 && requiresClaims(authorization)) {
        results.push({
          message: `'authorization' on ${where} needs 'authentication: oauth2' on the adapter.`,
          path,
        });
      }
    });
  } else if (check === "scopes" && isOAuth2) {
    const recognized = Array.isArray(authentication.scopes) ? authentication.scopes : [];
    declared.forEach(({ where, path, authorization }) => {
      const scopes = Array.isArray(authorization.scopes) ? authorization.scopes : [];
      scopes.forEach((scope, index) => {
        if (!recognized.includes(scope)) {
          results.push({
            message: `Scope '${scope}' required on ${where} is not listed in `
              + "'authentication.scopes'.",
            path: [...path, "scopes", index],
          });
        }
      });
    });
  }
  return results;
}

function checkMachineClients(adapter, adapterPath) {
  const authentication = adapter && typeof adapter === "object" && adapter.authentication;
  if (!authentication || authentication.type !== "oauth2"
      || authentication.machineClients !== true) {
    return [];
  }
  let where = null;
  if (adapter.type !== "mcp") {
    where = `a '${adapter.type}' adapter`;
  } else if (adapter.transport === "stdio") {
    where = "the stdio transport, which carries no access token";
  }
  if (where === null) {
    return [];
  }
  return [{
    message: `'authentication.machineClients' has no effect on ${where}: it only lists the OAuth `
      + "Client Credentials extension in the 'server/discover' result of an MCP adapter over HTTP.",
    path: [...adapterPath, "authentication", "machineClients"],
  }];
}

/** The `anonymous` check of one adapter (#1291). */
function checkAnonymous(adapter, declared) {
  if (adapter.type !== "mcp" || adapter.transport === "stdio") {
    return [];
  }
  const authentication = adapter.authentication;
  const results = [];
  declared.forEach(({ where, path, authorization }) => {
    if (authorization.access == null) {
      return;
    }
    if (!authentication || typeof authentication !== "object" || !authentication.type) {
      results.push({
        message: `'access' on ${where} needs 'authentication' on the adapter.`,
        path: [...path, "access"],
      });
    } else if (authorization.access === "anonymous" && authentication.required !== false) {
      results.push({
        message: `'access: anonymous' on ${where} needs 'authentication.required: false' on the `
          + "adapter: every request must carry a credential otherwise.",
        path: [...path, "access"],
      });
    }
  });
  return results;
}

/** The `shared-state` check of every MCP adapter of a document (#1291). */
function checkSharedState(document) {
  const capability = document.capability && typeof document.capability === "object"
    ? document.capability : {};
  const durable = isDurable(capability);
  const results = [];
  const scan = (exposes, basePath) => {
    if (!Array.isArray(exposes)) {
      return;
    }
    exposes.forEach((adapter, index) => {
      const shared = sharedState(adapter, capability, durable);
      if (shared.length === 0) {
        return;
      }
      const what = shared.length === 1 ? shared[0]
        : shared.slice(0, -1).join(", ") + " and " + shared[shared.length - 1];
      results.push({
        message: `Its anonymous tools create ${what}: every caller without a credential shares `
          + "them, as one guest owner. Their IDs act as bearer capabilities: a caller without a "
          + "credential who learns one can use it. Require a credential on these tools to keep "
          + "them per caller.",
        path: [...basePath, index, "authentication", "required"],
      });
    });
  };
  scan(capability.exposes, ["capability", "exposes"]);
  scan(document.exposes, ["exposes"]);
  return results;
}

/** What the anonymous tools of an MCP adapter with `required: false` create, in message order. */
function sharedState(adapter, capability, durable) {
  if (!adapter || typeof adapter !== "object" || adapter.type !== "mcp"
      || adapter.transport === "stdio") {
    return [];
  }
  const authentication = adapter.authentication;
  if (!authentication || typeof authentication !== "object" || !authentication.type
      || authentication.required !== false) {
    return [];
  }
  const files = adapter.files && typeof adapter.files === "object" ? adapter.files : null;
  const hostsDownloads = Boolean(files) && resendsCredential(authentication);
  const hostsUploads = Boolean(files && files.uploads && files.uploads.hosted === true);
  let tasks = false;
  let downloads = false;
  let uploads = false;
  entries(adapter.tools).forEach(([, tool]) => {
    if (!tool || typeof tool !== "object") {
      return;
    }
    // The nearest requirement applies: the tool's, else the adapter's
    const requirement = tool.authorization && typeof tool.authorization === "object"
      ? tool.authorization : adapter.authorization;
    if (!requirement || typeof requirement !== "object" || requirement.access !== "anonymous") {
      return;
    }
    const flow = flowOf(capability, tool.ref);
    const interaction = flow && flow.semantics && flow.semantics.interaction;
    tasks = tasks || (durable && Boolean(interaction) && interaction.mode === "task");
    downloads = downloads || hostsDownloads;
    uploads = uploads || (hostsUploads && !(flow && flow.upload)
      && (takesFiles(tool) || takesFiles(flow)));
  });
  return [tasks && "tasks", downloads && "download links", uploads && "upload slots"]
    .filter(Boolean);
}

/** Whether the capability's control port declares a durability mode other than `none`. */
function isDurable(capability) {
  const exposes = Array.isArray(capability.exposes) ? capability.exposes : [];
  const control = exposes.find((adapter) => adapter && adapter.type === "control");
  const mode = control && control.durability && control.durability.mode;
  return typeof mode === "string" && mode.trim() !== "" && mode !== "none";
}

/** The flow of a tool's `ref` (`namespace.flow`) in the document, or `null`. */
function flowOf(capability, ref) {
  if (typeof ref !== "string") {
    return null;
  }
  const dot = ref.indexOf(".");
  if (dot <= 0 || dot === ref.length - 1) {
    return null;
  }
  const namespace = ref.substring(0, dot);
  const name = ref.substring(dot + 1);
  for (const [, aggregate] of entries(capability.aggregates)) {
    if (aggregate && aggregate.namespace === namespace) {
      const found = entries(aggregate.flows).find(([key, , flowName]) =>
        key === name || flowName === name);
      return found && found[1] && typeof found[1] === "object" ? found[1] : null;
    }
  }
  return null;
}

/** Whether a tool or a flow declares an input of `type: file`. */
function takesFiles(unit) {
  return Boolean(unit) && entries(unit.inputParameters)
    .some(([, input]) => input && input.type === "file");
}

/**
 * Whether a client resends the adapter's credential to a hosted link: `bearer`, `basic`, `oauth2`
 * or an `apikey` in the query. Twin of `McpFileDownloads.resendsCredential`.
 */
function resendsCredential(authentication) {
  switch (authentication.type) {
    case "bearer":
    case "basic":
    case "oauth2":
      return true;
    case "apikey":
      return typeof authentication.placement === "string"
        && authentication.placement.toLowerCase() === "query";
    default:
      return false;
  }
}

/** Whether an `authorization` requires scopes or claims of the token. */
/** The `policy-replaces` check of one adapter (#1068). */
function checkPolicyReplaces(adapter, adapterPath) {
  const results = [];
  const blockOf = (owner) => (owner && owner.authorization
    && typeof owner.authorization === "object" ? owner.authorization : null);
  const check = (where, block, path, broaderWhere, broader) => {
    // An anonymous block cannot repeat scopes or claims: dropping them is its point
    if (!block || !block.policy || requiresClaims(block) || block.access === "anonymous"
        || !broader || !requiresClaims(broader)) {
      return;
    }
    const dropped = [];
    if (Array.isArray(broader.scopes) && broader.scopes.length > 0) {
      dropped.push(`scopes [${broader.scopes.join(", ")}]`);
    }
    if (broader.claims && typeof broader.claims === "object"
        && Object.keys(broader.claims).length > 0) {
      dropped.push(`claims [${Object.keys(broader.claims).join(", ")}]`);
    }
    results.push({
      message: `The 'authorization' on ${where} sets a 'policy' without 'scopes' or 'claims', so`
        + ` it replaces the one on ${broaderWhere} and no longer requires its`
        + ` ${dropped.join(" and ")}. Repeat them next to the 'policy' to keep requiring them.`,
      path: [...path, "authorization"],
    });
  };
  const adapterBlock = blockOf(adapter);
  if (adapter.type === "rest") {
    entries(adapter.resources).forEach(([resourceKey, resource, resourceName]) => {
      if (!resource || typeof resource !== "object") {
        return;
      }
      const resourcePath = [...adapterPath, "resources", resourceKey];
      const resourceBlock = blockOf(resource);
      check(`resource '${resourceName}'`, resourceBlock, resourcePath, "the adapter",
        adapterBlock);
      const broaderWhere = resourceBlock ? `resource '${resourceName}'` : "the adapter";
      const broader = resourceBlock || adapterBlock;
      entries(resource.operations).forEach(([operationKey, operation, name]) => {
        check(`operation '${resourceName}.${name}'`, blockOf(operation),
          [...resourcePath, "operations", operationKey], broaderWhere, broader);
      });
    });
  } else if (adapter.type === "mcp") {
    entries(adapter.tools).forEach(([toolKey, tool, toolName]) => {
      check(`tool '${toolName}'`, blockOf(tool), [...adapterPath, "tools", toolKey],
        "the adapter", adapterBlock);
    });
  }
  return results;
}

function requiresClaims(authorization) {
  const listed = (value) => (Array.isArray(value) ? value.length > 0
    : value && typeof value === "object" && Object.keys(value).length > 0);
  return Boolean(listed(authorization.scopes) || listed(authorization.claims));
}

function checkResourceEndpoint(adapter, adapterPath) {
  const authentication = adapter.authentication;
  if (adapter.type !== "mcp" || adapter.transport === "stdio"
      || !authentication || authentication.type !== "oauth2"
      || typeof authentication.resource !== "string" || authentication.audience != null
      || trimPath(adapter.path) === "") {
    return [];
  }
  const match = /^[A-Za-z][A-Za-z0-9+.-]*:\/\/[^/?#]*([^?#]*)/.exec(authentication.resource);
  if (!match) {
    return [];
  }
  const ancestor = trimPath(match[1]);
  const endpoint = trimPath(adapter.path);
  if (ancestor === "" || endpoint === ancestor || endpoint.startsWith(ancestor + "/")) {
    return [];
  }
  return [{
    message: "'authentication.resource' must be the endpoint path '" + adapter.path
      + "' or a parent of it: a client that follows MCP authorization, such as Claude with "
      + "enterprise-managed authorization, otherwise binds its tokens to the endpoint URL and "
      + "this adapter refuses them as 'Invalid audience'. Set resource to the endpoint's public "
      + "URL or a parent of it, unless a gateway serves the endpoint under that path.",
    path: [...adapterPath, "authentication", "resource"],
  }];
}

/** The path with a leading `/` and no trailing `/`; the root is an empty string. */
function trimPath(path) {
  if (typeof path !== "string") {
    return "";
  }
  let trimmed = path.startsWith("/") ? path : "/" + path;
  while (trimmed.endsWith("/")) {
    trimmed = trimmed.slice(0, -1);
  }
  return trimmed;
}

/** A section, inverted section, closing, partial or set-delimiter tag, or `{{.}}`. */
const UNSUPPORTED_TAG = /\{\{\s*(?:[#^/=>]|\.\s*\}\})/;

/** A `{{name}}` placeholder, its first segment being the input it reads. */
const PLACEHOLDER = /\{\{\{?\s*&?\s*([A-Za-z0-9_-]+)[A-Za-z0-9_.-]*\s*\}\}/g;

/** A path variable, `{{name}}` or `{name}`. Twin of `RestPaths.placeholders`. */
const PATH_VARIABLE = /\{\{([A-Za-z0-9_-]+)\}\}|\{([A-Za-z0-9_-]+)\}/g;

/** The names of a list or map of input parameters, added to `names`. */
function addInputNames(names, inputs) {
  entries(inputs).forEach(([key, input]) => {
    const name = Array.isArray(inputs) ? input && input.name : key;
    if (typeof name === "string") {
      names.add(name);
    }
  });
}

function hasSets(unit) {
  return unit && Array.isArray(unit.inputParameterSets) && unit.inputParameterSets.length > 0;
}

/**
 * The inputs a call to a REST resource (`operation` null) or operation carries, or `null` when
 * they cannot be told from the adapter (a `ref` or `inputParameterSets`). Twin of
 * `AuthorizationRules.undeclaredPolicyInputs` in the engine.
 */
function restNames(adapter, resource, operation) {
  if (hasSets(resource) || (operation && (operation.ref || hasSets(operation)))) {
    return null;
  }
  const names = new Set();
  if (typeof resource.path === "string") {
    for (const match of resource.path.matchAll(PATH_VARIABLE)) {
      names.add(match[1] || match[2]);
    }
  }
  if (operation || !resource.forward) {
    addInputNames(names, adapter.inputParameters);
    addInputNames(names, resource.inputParameters);
  }
  if (operation) {
    addInputNames(names, operation.inputParameters);
  }
  return names;
}

/**
 * Every `authorization` of the adapter, with where it is declared, its document path, and the
 * inputs its guarded call carries (`names`, `null` when unknown).
 */
function collectAuthorization(adapter, adapterPath) {
  const declared = [];
  const add = (where, owner, path, names) => {
    if (owner && owner.authorization && typeof owner.authorization === "object") {
      declared.push({ where, authorization: owner.authorization,
        path: [...path, "authorization"], names: names || null,
        namespace: typeof adapter.namespace === "string" ? adapter.namespace : null });
    }
  };
  add("the adapter", adapter, adapterPath);
  if (adapter.type === "rest") {
    entries(adapter.resources).forEach(([resourceKey, resource, resourceName]) => {
      if (!resource || typeof resource !== "object") {
        return;
      }
      const resourcePath = [...adapterPath, "resources", resourceKey];
      const operations = entries(resource.operations);
      let resourceNames = restNames(adapter, resource, null);
      operations.forEach(([, operation]) => {
        const operationNames = resourceNames && operation && typeof operation === "object"
          ? restNames(adapter, resource, operation) : null;
        resourceNames = operationNames
          ? new Set([...resourceNames, ...operationNames]) : null;
      });
      add(`resource '${resourceName}'`, resource, resourcePath, resourceNames);
      operations.forEach(([operationKey, operation, name]) => {
        add(`operation '${resourceName}.${name}'`, operation,
          [...resourcePath, "operations", operationKey],
          operation && typeof operation === "object"
            ? restNames(adapter, resource, operation) : null);
      });
    });
  } else if (adapter.type === "mcp") {
    entries(adapter.tools).forEach(([toolKey, tool, toolName]) => {
      let names = null;
      if (tool && typeof tool === "object" && !tool.ref && !hasSets(tool)) {
        names = new Set();
        addInputNames(names, adapter.inputParameters);
        addInputNames(names, tool.inputParameters);
      }
      add(`tool '${toolName}'`, tool, [...adapterPath, "tools", toolKey], names);
    });
    entries(adapter.resources).forEach(([resourceKey, resource, resourceName]) => {
      add(`resource '${resourceName}'`, resource, [...adapterPath, "resources", resourceKey]);
    });
    entries(adapter.prompts).forEach(([promptKey, prompt, promptName]) => {
      add(`prompt '${promptName}'`, prompt, [...adapterPath, "prompts", promptKey]);
    });
  }
  return declared;
}

/** [key, value, display name] of a map keyed by name, or of a list of named entries. */
function entries(collection) {
  if (Array.isArray(collection)) {
    return collection.map((value, index) =>
      [index, value, (value && (value.name || value.path)) || String(index)]);
  }
  if (collection && typeof collection === "object") {
    return Object.entries(collection).map(([key, value]) => [key, value, key]);
  }
  return [];
}
