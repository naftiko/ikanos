/**
 * Spectral custom function: cache-hints
 *
 * Checks the cache settings of exposed adapters (`ttlMs`, `cacheScope`,
 * `ttlFromUpstream`) against what the rest of the capability declares, mirroring
 * how the engine applies them (#1022). One function serves two rules, selected by
 * the `check` option:
 *
 * - `caller-dependent`: an effective `cacheScope: public` where the answer can
 *   depend on the caller and can be cached. MCP: the adapter authenticates its
 *   callers or identifies them through `trust`, and the results get a positive
 *   `ttlMs` (MCP's default is 0) or the resource reads it from its upstream
 *   (`ttlFromUpstream`, where it has an effect). REST: on a `GET` operation that sends `Cache-Control`
 *   (a positive `ttlMs` on the operation or the adapter), the adapter authenticates
 *   its callers or an input is read from outside the URL (`in: header`, or the
 *   body, where an input without `in` is read), unless the input has a literal
 *   `value`, which never reads the request. Inputs from `inputParameterSets` count
 *   as the engine expands them. It can be intended, so it warns.
 * - `ttl-from-upstream-no-effect`: `ttlFromUpstream: true` on an MCP resource
 *   whose read does not come from a single HTTP answer: a static `location`,
 *   `steps`, a `ref` to an aggregate flow, or a call to an MCP consumed adapter.
 *   (A resource's own `call:` cannot name a flow: `ikanos-exposes-call-not-flow`
 *   already reports that.)
 *
 * Walks both `capability.*` and root-level sections (shared section documents).
 * Keyed maps and arrays are both accepted for robustness.
 */
const URL_LOCATIONS = new Set(["path", "query"]);

export default function cacheHints(targetVal, options) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const check = options && options.check;
  const capability = targetVal.capability && typeof targetVal.capability === "object"
    ? targetVal.capability : {};
  const context = {
    consumes: [...asArray(targetVal.consumes), ...asArray(capability.consumes)],
  };
  const results = [];
  scan(targetVal.exposes, ["exposes"], check, context, results);
  scan(capability.exposes, ["capability", "exposes"], check, context, results);
  return results;
}

function scan(exposes, basePath, check, context, results) {
  asArray(exposes).forEach((adapter, index) => {
    if (!adapter || typeof adapter !== "object") {
      return;
    }
    const path = [...basePath, index];
    if (check === "caller-dependent") {
      if (adapter.type === "rest") {
        restCallerDependent(adapter, path, results);
      } else if (adapter.type === "mcp") {
        mcpCallerDependent(adapter, path, context, results);
      }
    } else if (check === "ttl-from-upstream-no-effect" && adapter.type === "mcp") {
      mcpTtlFromUpstream(adapter, path, context, results);
    }
  });
}

function restCallerDependent(adapter, path, results) {
  const sets = adapter.definitions && typeof adapter.definitions === "object"
    ? adapter.definitions.inputParameterSets : null;
  const adapterInput = inputOutsideUrl(effectiveInputs(adapter, null));
  for (const [resKey, resource] of entries(adapter.resources)) {
    const resourceInput = inputOutsideUrl(effectiveInputs(resource, sets));
    for (const [opKey, operation] of entries(resource && resource.operations)) {
      if (!operation || String(operation.method).toUpperCase() !== "GET") {
        continue;
      }
      const ttlMs = operation.ttlMs !== undefined ? operation.ttlMs : adapter.ttlMs;
      const ownScope = operation.cacheScope !== undefined;
      const scope = ownScope ? operation.cacheScope : adapter.cacheScope;
      if (scope !== "public" || !(ttlMs > 0)) {
        continue;
      }
      const input = inputOutsideUrl(effectiveInputs(operation, sets))
        || resourceInput || adapterInput;
      if (!adapter.authentication && !input) {
        continue;
      }
      const why = adapter.authentication
        ? "the adapter authenticates its callers"
        : "input '" + input + "' is read from outside the URL";
      results.push({
        message: "REST operation '" + opKey + "'" + ofAdapter(adapter)
          + " answers are cacheScope public"
          + (ownScope ? "" : " (from the adapter)") + ", but " + why
          + ". Check that no answer depends on the caller, or use auto.",
        path: ownScope
          ? [...path, "resources", resKey, "operations", opKey, "cacheScope"]
          : [...path, "cacheScope"],
      });
    }
  }
}

function mcpCallerDependent(adapter, path, context, results) {
  const trustMode = adapter.trust && adapter.trust.mode;
  const identified = trustMode && trustMode !== "none";
  if (!adapter.authentication && !identified) {
    return;
  }
  const why = adapter.authentication
    ? "the adapter authenticates its callers"
    : "callers are identified (trust: " + trustMode + ")";
  const resources = entries(adapter.resources);
  // The adapter's scope covers lists (with its ttlMs) and the resources that set no scope
  const adapterScopeCached = adapter.ttlMs > 0 || resources.some(([, resource]) =>
    resource && resource.cacheScope === undefined
      && mcpResourceCached(adapter, resource, context));
  if (adapter.cacheScope === "public" && adapterScopeCached) {
    results.push({
      message: "MCP adapter" + named(adapter) + " results are cacheScope public, but " + why
        + ". Check that no result depends on the caller, or use auto.",
      path: [...path, "cacheScope"],
    });
  }
  for (const [key, resource] of resources) {
    if (resource && resource.cacheScope === "public"
      && mcpResourceCached(adapter, resource, context)) {
      results.push({
        message: "MCP resource '" + key + "'" + ofAdapter(adapter)
          + " is cacheScope public, but " + why
          + ". Check that no result depends on the caller, or use auto.",
        path: [...path, "resources", key, "cacheScope"],
      });
    }
  }
}

/**
 * Whether reads of an MCP resource can be cached: a positive `ttlMs` (its own, else
 * the adapter's; MCP's default is 0), or a TTL read from its upstream, when
 * `ttlFromUpstream` has an effect there.
 */
function mcpResourceCached(adapter, resource, context) {
  const ttlMs = resource.ttlMs !== undefined ? resource.ttlMs : adapter.ttlMs;
  return ttlMs > 0
    || (resource.ttlFromUpstream === true && !ttlFromUpstreamNoEffect(resource, context));
}

function mcpTtlFromUpstream(adapter, path, context, results) {
  for (const [key, resource] of entries(adapter.resources)) {
    if (!resource || resource.ttlFromUpstream !== true) {
      continue;
    }
    const reason = ttlFromUpstreamNoEffect(resource, context);
    if (reason) {
      results.push({
        message: "ttlFromUpstream has no effect on MCP resource '" + key + "'"
          + ofAdapter(adapter) + ": " + reason
          + ". Set ttlMs instead.",
        path: [...path, "resources", key, "ttlFromUpstream"],
      });
    }
  }
}

/** Why `ttlFromUpstream` has no effect on an MCP resource, or null when it can. */
function ttlFromUpstreamNoEffect(resource, context) {
  if (resource.location) {
    return "a static resource has no upstream";
  }
  if (resource.steps) {
    return "with steps, no single upstream answer speaks for the result";
  }
  if (typeof resource.ref === "string") {
    return "through an aggregate flow, no single upstream answer speaks for the result";
  }
  return typeof resource.call === "string" ? callTargetReason(resource.call, context) : null;
}

/**
 * Why a `namespace.operation` call yields no upstream freshness, or null when it can. A consumed
 * MCP resource, or skill (fetched as a resource read), gives its upstream's `ttlMs`; a consumed
 * MCP tool gives none.
 */
function callTargetReason(call, context) {
  const dot = call.indexOf(".");
  const namespace = dot < 0 ? call : call.slice(0, dot);
  const name = dot < 0 ? "" : call.slice(dot + 1);
  const consumed = context.consumes.find((c) => c && c.namespace === namespace);
  if (!consumed || consumed.type !== "mcp") {
    return null;
  }
  for (const reads of [consumed.resources, consumed.skills]) {
    if (reads && typeof reads === "object"
        && Object.prototype.hasOwnProperty.call(reads, name)) {
      return null;
    }
  }
  return "MCP tools send no caching hints";
}

/**
 * The inputs of a REST resource or operation as the engine runs them, as
 * `[name, input]` pairs: the entries of its `inputParameterSets` (from the adapter's
 * `definitions`), in order, then its own `inputParameters`, an own entry replacing a
 * set's entry of the same name whole (as `DefinitionsExpander` does). An unknown set
 * contributes nothing; `ikanos-definitions-references` reports it.
 */
function effectiveInputs(unit, sets) {
  if (!unit || typeof unit !== "object") {
    return [];
  }
  const own = byName(entries(unit.inputParameters));
  const ownNames = new Set(own.map(([name]) => name));
  const fromSets = [];
  for (const setName of asArray(unit.inputParameterSets)) {
    const set = sets && typeof sets === "object" && typeof setName === "string"
      && Object.prototype.hasOwnProperty.call(sets, setName) ? sets[setName] : null;
    for (const [name, param] of byName(entries(set))) {
      if (!ownNames.has(name)) {
        fromSets.push([name, param]);
      }
    }
  }
  return [...fromSets, ...own];
}

/** `[key, input]` entries as `[name, input]`: an input's `name`, else its key. */
function byName(inputEntries) {
  return inputEntries.map(([key, param]) => [
    param && typeof param === "object" && typeof param.name === "string" ? param.name : String(key),
    param,
  ]);
}

/**
 * Name of the first input read from outside the URL (header or body), or null. An
 * input with a literal `value` (not a JSONPath) never reads the request: it does not count.
 */
function inputOutsideUrl(inputs) {
  for (const [name, param] of inputs) {
    if (!param || typeof param !== "object" || hasLiteralValue(param)) {
      continue;
    }
    const location = typeof param.in === "string" ? param.in.toLowerCase() : "body";
    if (!URL_LOCATIONS.has(location)) {
      return name;
    }
  }
  return null;
}

function hasLiteralValue(param) {
  const value = param.value;
  return value !== undefined && value !== null
    && !(typeof value === "string" && value.trim().startsWith("$"));
}

/** ` 'namespace'` of an adapter, for messages, or nothing when it has none. */
function named(adapter) {
  return typeof adapter.namespace === "string" ? " '" + adapter.namespace + "'" : "";
}

/** ` of adapter 'namespace'`, for messages, or nothing when it has none. */
function ofAdapter(adapter) {
  return typeof adapter.namespace === "string" ? " of adapter '" + adapter.namespace + "'" : "";
}

function asArray(value) {
  return Array.isArray(value) ? value : [];
}

function entries(collection) {
  if (Array.isArray(collection)) {
    return collection.map((value, i) => [i, value]);
  }
  if (collection && typeof collection === "object") {
    return Object.entries(collection);
  }
  return [];
}
