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
  const scan = (exposes, basePath) => {
    if (!Array.isArray(exposes)) {
      return;
    }
    exposes.forEach((adapter, index) => {
      if (check === "machine-clients") {
        results.push(...checkMachineClients(adapter, [...basePath, index]));
      } else if (adapter && typeof adapter === "object"
          && (adapter.type === "rest" || adapter.type === "mcp")) {
        results.push(...checkAdapter(adapter, [...basePath, index], check));
      }
    });
  };
  scan(document.capability && document.capability.exposes, ["capability", "exposes"]);
  scan(document.exposes, ["exposes"]);
  return results;
}

/** The results of one check on one adapter, whose document path is `adapterPath`. */
function checkAdapter(adapter, adapterPath, check) {
  const declared = collectAuthorization(adapter, adapterPath);
  const authentication = adapter.authentication;
  const isOAuth2 = authentication && authentication.type === "oauth2";

  if (check === "unenforced") {
    // `schedules.adminScope` reads a scope and requires it on no call: listing it promises nothing
    const adminScope = adapter.schedules && typeof adapter.schedules === "object"
      ? adapter.schedules.adminScope : undefined;
    const scopes = isOAuth2 && Array.isArray(authentication.scopes)
      && authentication.scopes.filter((scope) => scope !== adminScope);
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

/** Every `authorization` of the adapter, with where it is declared and its document path. */
function collectAuthorization(adapter, adapterPath) {
  const declared = [];
  const add = (where, owner, path) => {
    if (owner && owner.authorization && typeof owner.authorization === "object") {
      declared.push({ where, authorization: owner.authorization, path: [...path, "authorization"] });
    }
  };
  add("the adapter", adapter, adapterPath);
  if (adapter.type === "rest") {
    entries(adapter.resources).forEach(([resourceKey, resource, resourceName]) => {
      const resourcePath = [...adapterPath, "resources", resourceKey];
      add(`resource '${resourceName}'`, resource, resourcePath);
      entries(resource && resource.operations).forEach(([operationKey, operation, name]) => {
        add(`operation '${resourceName}.${name}'`, operation,
          [...resourcePath, "operations", operationKey]);
      });
    });
  } else if (adapter.type === "mcp") {
    entries(adapter.tools).forEach(([toolKey, tool, toolName]) => {
      add(`tool '${toolName}'`, tool, [...adapterPath, "tools", toolKey]);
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
