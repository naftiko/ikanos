/**
 * Polychro rule function: mcp-files
 *
 * Checks the file inputs and file transfer targets of the experimental MCP files
 * extension (`io.modelcontextprotocol/files`). Select the check with
 * `functionOptions.check`:
 *
 *   - "max-size":     a `type: file` input declares no `maxSize`;
 *   - "accept":       a `type: file` input declares no `accept`.
 *                     Both cover the inputs of aggregate flows and of exposed MCP
 *                     tools, and the input parameter sets of their `definitions`;
 *   - "target-https": a consumed HTTP operation that a flow's `upload.presign` or
 *                     `upload.verify` calls, or that an MCP tool with `download`
 *                     calls (its `call`, the `what` of its `call` steps, or those of the flow it
 *                     `ref`s), or that a REST operation with `download` calls (the
 *                     same way), has a `baseUri` that is neither `https` nor `http` on
 *                     a loopback host. Its answer carries the presigned URL or the
 *                     download URL the client is sent to. A `baseUri` whose scheme
 *                     comes from a binding, and a namespace imported from another
 *                     document, are out of reach of a single-document lint and skipped;
 *   - "omit-allowlist": an MCP adapter with `files` returns `credentials: omit`
 *                     targets (a tool that `ref`s a flow with `upload`, or a tool with
 *                     `download`) but declares no `files.allowedOrigins`, and a
 *                     REST adapter with an operation that declares `download`
 *                     (answered with a redirect) declares none either;
 *   - "single-use":   a flow with `upload` whose `semantics` say neither `safe` nor
 *                     `idempotent`, and a tool that takes hosted uploads
 *                     (`files.uploads.hosted: true`) whose resolved hints say neither
 *                     `readOnly` nor `idempotent`, get a single-use `requestState`;
 *   - "file-placement": `accept` or `maxSize` on an input that is not `type: file`,
 *                     and `type: file`, `accept` or `maxSize` on an input of a consumed
 *                     adapter, where the engine never checks them;
 *   - "hosted-stdio": `files.uploads.hosted: true` on the `stdio` transport;
 *   - "hosted-credential": `files.uploads.hosted: true` behind a header `apikey` or
 *                     `digest`, which a client cannot resend to a hosted target;
 *   - "files-credential": `files` behind a header `apikey` or `digest`: hosted
 *                     download links are not issued, the results stay inline;
 *   - "upload-elicit": a tool that takes files out of band (a `ref` to a flow with
 *                     `upload`, or hosted uploads) and may ask for input (`elicit`);
 *   - "download-needs-files": a tool with `download` on an adapter without `files`;
 *   - "file-input-needs-files": a tool that takes a file on an adapter without `files`;
 *   - "upload-takes-file": a flow with `upload` that takes no file;
 *   - "upload-accept-peek": a flow with `upload` whose file input declares `accept` but
 *                     whose `verify` has no `peek` call.
 *
 * Walks both `capability.*` and root-level sections (shared section documents).
 * Keyed maps and arrays are both accepted. Messages never quote a Mustache
 * expression: the linter could read double braces as a placeholder.
 */
const HTTPS_OR_LOOPBACK =
  /^(https:\/\/|http:\/\/(localhost|127\.0\.0\.1|\[::1\])(:[0-9]+)?(\/|$)|\{\{[A-Za-z0-9_.-]+\}\}(\/[^{]*)?$)/i;

export default function mcpFiles(targetVal, options) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const model = buildModel(targetVal);
  const check = options && options.check;
  if (check === "max-size") {
    return checkFileInputs(model, "maxSize");
  }
  if (check === "accept") {
    return checkFileInputs(model, "accept");
  }
  if (check === "target-https") {
    return checkTargetHttps(model);
  }
  if (check === "omit-allowlist") {
    return checkOmitAllowlist(model);
  }
  if (check === "single-use") {
    return checkSingleUse(model);
  }
  if (check === "file-placement") {
    return checkFilePlacement(model, targetVal);
  }
  if (check === "hosted-stdio") {
    return checkHostedStdio(model);
  }
  if (check === "hosted-credential") {
    return checkCredential(model, true);
  }
  if (check === "files-credential") {
    return checkCredential(model, false);
  }
  if (check === "upload-elicit") {
    return checkUploadElicit(model);
  }
  if (check === "download-needs-files") {
    return checkNeedsFiles(model, true);
  }
  if (check === "file-input-needs-files") {
    return checkNeedsFiles(model, false);
  }
  if (check === "upload-takes-file") {
    return checkUploadTakesFile(model);
  }
  if (check === "upload-accept-peek") {
    return checkUploadAcceptPeek(model);
  }
  return;
}

function buildModel(doc) {
  const capability = doc.capability && typeof doc.capability === "object" ? doc.capability : {};
  const sections = (name) => [
    { list: doc[name], base: [name] },
    { list: capability[name], base: ["capability", name] },
  ];

  const consumes = new Map(); // namespace -> consumed adapter (imports excluded)
  for (const { list } of sections("consumes")) {
    for (const [, consumed] of entries(list)) {
      if (consumed && typeof consumed.namespace === "string"
        && typeof consumed.import !== "string") {
        consumes.set(consumed.namespace, consumed);
      }
    }
  }

  const flows = new Map(); // "ns.flow" -> { flow, path, sets, setsPath }
  for (const { list, base } of sections("aggregates")) {
    for (const [aggKey, aggregate] of entries(list)) {
      if (!aggregate || typeof aggregate.namespace !== "string") {
        continue;
      }
      const aggPath = [...base, aggKey];
      for (const [flowKey, flow] of entries(aggregate.flows)) {
        if (flow && typeof flow === "object") {
          flows.set(aggregate.namespace + "." + flowKey, {
            name: aggregate.namespace + "." + flowKey,
            flow,
            path: [...aggPath, "flows", flowKey],
            owner: aggregate,
            ownerPath: aggPath,
          });
        }
      }
    }
  }

  const adapters = []; // MCP exposes adapters, with their path
  const restAdapters = []; // REST exposes adapters, with their path
  for (const { list, base } of sections("exposes")) {
    for (const [key, adapter] of entries(list)) {
      if (adapter && adapter.type === "mcp") {
        adapters.push({ adapter, path: [...base, key] });
      } else if (adapter && adapter.type === "rest") {
        restAdapters.push({ adapter, path: [...base, key] });
      }
    }
  }

  const aggregates = [];
  for (const { list, base } of sections("aggregates")) {
    for (const [key, aggregate] of entries(list)) {
      if (aggregate && typeof aggregate === "object") {
        aggregates.push({ owner: aggregate, path: [...base, key] });
      }
    }
  }
  return { consumes, flows, adapters, restAdapters, aggregates };
}

// ── file inputs ──────────────────────────────────────────────────────

function checkFileInputs(model, field) {
  const results = [];
  const report = (key, input, path, where) => {
    if (!isFile(input) || present(input[field])) {
      return;
    }
    const name = typeof input.name === "string" ? input.name : String(key);
    results.push({
      message: field === "maxSize"
        ? "File input '" + name + "' of " + where + " declares no maxSize. Bound it (such as"
          + " 50MiB): without it, an inline file is bounded only by the adapter's"
          + " maxInlineBytes or maxBinarySize, a hosted upload only by its quota, and a"
          + " presigned upload by nothing Ikanos checks before the storage accepts it."
        : "File input '" + name + "' of " + where + " declares no accept. List the media"
          + " types or extensions it takes: files are untrusted, and accept is what refuses"
          + " the others before the flow runs.",
      path: [...path, key],
    });
  };
  for (const { owner, path } of model.aggregates) {
    for (const [flowKey, flow] of entries(owner.flows)) {
      for (const [name, input] of entries(flow && flow.inputParameters)) {
        report(name, input, [...path, "flows", flowKey, "inputParameters"],
          "flow '" + owner.namespace + "." + flowKey + "'");
      }
    }
    reportSets(owner, path, "aggregate '" + owner.namespace + "'", report);
  }
  for (const { adapter, path } of model.adapters) {
    for (const [toolKey, tool] of entries(adapter.tools)) {
      for (const [name, input] of entries(tool && tool.inputParameters)) {
        report(name, input, [...path, "tools", toolKey, "inputParameters"],
          "MCP tool '" + toolKey + "'");
      }
    }
    reportSets(adapter, path, "MCP adapter '" + adapter.namespace + "'", report);
  }
  return results;
}

function reportSets(owner, path, where, report) {
  const sets = owner.definitions && owner.definitions.inputParameterSets;
  for (const [setKey, set] of entries(sets)) {
    for (const [name, input] of entries(set)) {
      report(name, input, [...path, "definitions", "inputParameterSets", setKey],
        "input parameter set '" + setKey + "' of " + where);
    }
  }
}

function isFile(input) {
  return input && typeof input === "object" && input.type === "file";
}

function present(value) {
  return value !== undefined && value !== null && !(Array.isArray(value) && value.length === 0);
}

/** Whether a unit (flow or tool) takes a file: its own inputs or its input parameter sets. */
function takesFile(unit, owner) {
  if (entries(unit && unit.inputParameters).some(([, input]) => isFile(input))) {
    return true;
  }
  const sets = owner && owner.definitions && owner.definitions.inputParameterSets;
  return asArray(unit && unit.inputParameterSets).some((setName) =>
    typeof setName === "string" && sets && typeof sets === "object"
      && entries(sets[setName]).some(([, input]) => isFile(input)));
}

// ── transfer targets ─────────────────────────────────────────────────

function checkTargetHttps(model) {
  const results = [];
  const checkCall = (call, path, role) => {
    const target = split(call);
    const consumed = target && model.consumes.get(target.namespace);
    if (!consumed || consumed.type !== "http" || typeof consumed.baseUri !== "string"
      || HTTPS_OR_LOOPBACK.test(consumed.baseUri.trim())) {
      return;
    }
    results.push({
      message: role + " calls '" + call + "', but consumed adapter '" + target.namespace
        + "' has a baseUri that is not https. Its answer carries the URL the client sends"
        + " the file to, or gets it from, with no credential: fetch it over https.",
      path,
    });
  };
  for (const { name, flow, path } of model.flows.values()) {
    const upload = flow.upload;
    if (!upload || typeof upload !== "object") {
      continue;
    }
    for (const step of ["presign", "verify"]) {
      if (upload[step] && typeof upload[step].call === "string") {
        checkCall(upload[step].call, [...path, "upload", step, "call"],
          "upload." + step + " of flow '" + name + "'");
      }
    }
  }
  for (const { adapter, path } of model.adapters) {
    for (const [toolKey, tool] of entries(adapter.tools)) {
      if (!tool || !tool.download) {
        continue;
      }
      const role = "MCP tool '" + toolKey + "', which declares download,";
      const toolPath = [...path, "tools", toolKey];
      for (const { call, callPath } of callsOf(tool, toolPath)) {
        checkCall(call, callPath, role);
      }
      const flow = typeof tool.ref === "string" ? model.flows.get(tool.ref) : null;
      if (flow) {
        for (const { call, callPath } of callsOf(flow.flow, flow.path)) {
          checkCall(call, callPath, role + " through flow '" + flow.name + "',");
        }
      }
    }
  }
  for (const { operation, opKey, opPath } of restDownloads(model)) {
    const role = "REST operation '" + opKey + "', which declares download,";
    for (const { call, callPath } of callsOf(operation, opPath)) {
      checkCall(call, callPath, role);
    }
    const flow = typeof operation.ref === "string" ? model.flows.get(operation.ref) : null;
    if (flow) {
      for (const { call, callPath } of callsOf(flow.flow, flow.path)) {
        checkCall(call, callPath, role + " through flow '" + flow.name + "',");
      }
    }
  }
  return results;
}

/** The REST operations that declare `download`, with their adapter and path. */
function restDownloads(model) {
  const found = [];
  for (const { adapter, path } of model.restAdapters) {
    for (const [resKey, resource] of entries(adapter.resources)) {
      if (!resource || typeof resource !== "object") {
        continue;
      }
      for (const [opKey, operation] of entries(resource.operations)) {
        if (operation && typeof operation === "object" && operation.download) {
          found.push({
            adapter,
            adapterPath: path,
            operation,
            opKey,
            opPath: [...path, "resources", resKey, "operations", opKey],
          });
        }
      }
    }
  }
  return found;
}

/** The `call` of a unit and the `what` of its `call` steps, nested ones too, with their paths. */
function callsOf(unit, path) {
  const calls = [];
  if (typeof unit.call === "string") {
    calls.push({ call: unit.call, callPath: [...path, "call"] });
  }
  for (const [locator, step] of allSteps(unit.steps)) {
    if (step && step.type === "call" && typeof step.what === "string") {
      calls.push({ call: step.what, callPath: [...path, "steps", ...locator, "what"] });
    }
  }
  return calls;
}

/**
 * Every step of a step list, depth first, with its locator relative to the
 * list: each step, then the tracks of a `parallel` step, the steps of a
 * `sequence`, the `do` of a `forEach` and the paths of a `choice`.
 */
function allSteps(collection) {
  const all = [];
  for (const [key, step] of entries(collection)) {
    all.push([[key], step]);
    if (step && typeof step === "object") {
      for (const inner of ["tracks", "steps"]) {
        if (Array.isArray(step[inner])) {
          for (const [locator, nested] of allSteps(step[inner])) {
            all.push([[key, inner, ...locator], nested]);
          }
        }
      }
      for (const body of ["do", "then", "else"]) {
        if (step[body] && typeof step[body] === "object" && !Array.isArray(step[body])) {
          for (const [locator, nested] of allSteps([step[body]])) {
            all.push([[key, body, ...locator.slice(1)], nested]);
          }
        }
      }
    }
  }
  return all;
}

function checkOmitAllowlist(model) {
  const results = [];
  for (const { adapter, path } of model.adapters) {
    const files = adapter.files;
    if (!files || typeof files !== "object" || present(files.allowedOrigins)) {
      continue;
    }
    const tools = [];
    for (const [toolKey, tool] of entries(adapter.tools)) {
      if (!tool) {
        continue;
      }
      const flow = typeof tool.ref === "string" ? model.flows.get(tool.ref) : null;
      if (tool.download || (flow && flow.flow.upload)) {
        tools.push("'" + toolKey + "'");
      }
    }
    if (tools.length > 0) {
      results.push({
        message: "MCP adapter '" + adapter.namespace + "' returns credentials: omit targets"
          + " (presigned uploads or download URLs, from tool" + (tools.length > 1 ? "s " : " ")
          + tools.join(", ") + ") but declares no files.allowedOrigins. The client's host"
          + " approves the call before it sees the target: list the origins your storage"
          + " uses, and the adapter refuses any other.",
        path: [...path, "files"],
      });
    }
  }
  const restByAdapter = new Map(); // adapter -> { path, operations }
  for (const { adapter, adapterPath, opKey } of restDownloads(model)) {
    const files = adapter.files;
    if (files && typeof files === "object" && present(files.allowedOrigins)) {
      continue;
    }
    if (!restByAdapter.has(adapter)) {
      restByAdapter.set(adapter, { path: adapterPath, operations: [] });
    }
    restByAdapter.get(adapter).operations.push("'" + opKey + "'");
  }
  for (const [adapter, { path, operations }] of restByAdapter) {
    const hasFiles = adapter.files && typeof adapter.files === "object";
    results.push({
      message: "REST adapter '" + adapter.namespace + "' redirects callers to download URLs"
        + " (from operation" + (operations.length > 1 ? "s " : " ") + operations.join(", ")
        + ") but declares no files.allowedOrigins. The upstream decides where callers are"
        + " sent: list the origins your storage uses, and the adapter refuses any other.",
      path: hasFiles ? [...path, "files"] : path,
    });
  }
  return results;
}

// ── single-use requestState ──────────────────────────────────────────

function checkSingleUse(model) {
  const results = [];
  for (const { name, flow, path, owner } of model.flows.values()) {
    if (!flow.upload || typeof flow.upload !== "object" || !takesFile(flow, owner)) {
      continue;
    }
    const semantics = flow.semantics && typeof flow.semantics === "object" ? flow.semantics : {};
    if (semantics.safe === true || semantics.idempotent === true) {
      continue;
    }
    results.push({
      message: "Flow '" + name + "' takes presigned uploads and is not idempotent: over MCP,"
        + " the requestState of its upload_required result runs it once only, and a second"
        + " retry with it is refused (-32602), so a client that lost the answer must call the"
        + " tool again and upload again. Declare semantics.idempotent: true if running it"
        + " twice is harmless.",
      path: [...path, "upload"],
    });
  }
  for (const { adapter, path } of model.adapters) {
    const uploads = adapter.files && adapter.files.uploads;
    if (!uploads || uploads.hosted !== true) {
      continue;
    }
    for (const [toolKey, tool] of entries(adapter.tools)) {
      if (!tool) {
        continue;
      }
      const flow = typeof tool.ref === "string" ? model.flows.get(tool.ref) : null;
      if (flow && flow.flow.upload) {
        continue; // presigned, reported on the flow
      }
      if (!takesFile(tool, adapter) && !(flow && takesFile(flow.flow, flow.owner))) {
        continue;
      }
      if (resolvedHint(tool, flow, adapter, "readOnly", "safe") === true
        || resolvedHint(tool, flow, adapter, "idempotent", "idempotent") === true) {
        continue;
      }
      results.push({
        message: "MCP tool '" + toolKey + "' takes hosted uploads and is not readOnly or"
          + " idempotent: the requestState of its upload_required result runs it once only,"
          + " and a second retry with it is refused (-32602), so a client that lost the"
          + " answer must call the tool again and upload again. The bytes stay until the"
          + " requestState expires. Declare hints.idempotent: true if running it twice is"
          + " harmless.",
        path: [...path, "tools", toolKey],
      });
    }
  }
  return results;
}

/** A hint of a tool: its own, else its flow's semantics, else the adapter's hints. */
function resolvedHint(tool, flow, adapter, hint, semantic) {
  const own = tool.hints && typeof tool.hints === "object" ? tool.hints[hint] : undefined;
  if (own !== undefined) {
    return own;
  }
  // McpToolHintsSpec.merge: a tool that declares destructive: true without its own readOnly
  // resolves readOnly to false, whatever its flow's semantics or the adapter's hints say
  if (hint === "readOnly" && tool.hints && typeof tool.hints === "object"
    && tool.hints.destructive === true) {
    return false;
  }
  const semantics = flow && flow.flow.semantics && typeof flow.flow.semantics === "object"
    ? flow.flow.semantics[semantic] : undefined;
  if (semantics !== undefined) {
    return semantics;
  }
  return adapter.hints && typeof adapter.hints === "object" ? adapter.hints[hint] : undefined;
}

// ── placement and load-time refusals the schema cannot express ───────

function checkFilePlacement(model, doc) {
  const results = [];
  const misplaced = (key, input, path, where) => {
    if (!input || typeof input !== "object" || isFile(input)
      || (!present(input.accept) && !present(input.maxSize))) {
      return;
    }
    results.push({
      message: "Input '" + (typeof input.name === "string" ? input.name : String(key)) + "' of "
        + where + " declares accept or maxSize but is not type: file, so they are ignored."
        + " Set type: file, or remove them.",
      path: [...path, key],
    });
  };
  for (const { owner, path } of model.aggregates) {
    for (const [flowKey, flow] of entries(owner.flows)) {
      for (const [name, input] of entries(flow && flow.inputParameters)) {
        misplaced(name, input, [...path, "flows", flowKey, "inputParameters"],
          "flow '" + owner.namespace + "." + flowKey + "'");
      }
    }
    forEachSet(owner, path, (setKey, name, input, setPath) =>
      misplaced(name, input, setPath, "input parameter set '" + setKey + "'"));
  }
  for (const { adapter, path } of model.adapters) {
    for (const [toolKey, tool] of entries(adapter.tools)) {
      for (const [name, input] of entries(tool && tool.inputParameters)) {
        misplaced(name, input, [...path, "tools", toolKey, "inputParameters"],
          "MCP tool '" + toolKey + "'");
      }
    }
    forEachSet(adapter, path, (setKey, name, input, setPath) =>
      misplaced(name, input, setPath, "input parameter set '" + setKey + "'"));
  }
  // Consumed adapters never take a file: the engine checks file inputs on exposed units only
  const capability = doc.capability && typeof doc.capability === "object" ? doc.capability : {};
  for (const [base, list] of [[["consumes"], doc.consumes],
    [["capability", "consumes"], capability.consumes]]) {
    for (const [key, consumed] of entries(list)) {
      walkConsumedInputs(consumed, [...base, key], results);
    }
  }
  return results;
}

function walkConsumedInputs(node, path, results) {
  if (!node || typeof node !== "object") {
    return;
  }
  for (const [key, value] of entries(node)) {
    if (key === "inputParameters") {
      for (const [name, input] of entries(value)) {
        if (input && typeof input === "object"
          && (isFile(input) || present(input.accept) || present(input.maxSize))) {
          results.push({
            message: "Input '" + (typeof input.name === "string" ? input.name : String(name))
              + "' of a consumed operation declares type: file, accept or maxSize, which only"
              + " exposed MCP tool and flow inputs support: the engine never checks them here."
              + " Take the file on the exposed side and pass its bytes with a binary body or a"
              + " multipart form.",
            path: [...path, key, name],
          });
        }
      }
    } else if (value && typeof value === "object") {
      walkConsumedInputs(value, [...path, key], results);
    }
  }
}

function forEachSet(owner, path, fn) {
  const sets = owner.definitions && owner.definitions.inputParameterSets;
  for (const [setKey, set] of entries(sets)) {
    for (const [name, input] of entries(set)) {
      fn(setKey, name, input, [...path, "definitions", "inputParameterSets", setKey]);
    }
  }
}

function checkHostedStdio(model) {
  const results = [];
  for (const { adapter, path } of model.adapters) {
    if (adapter.files && adapter.files.uploads && adapter.files.uploads.hosted === true
      && adapter.transport === "stdio") {
      results.push({
        message: "MCP adapter '" + adapter.namespace + "' hosts uploads (files.uploads.hosted)"
          + " on the stdio transport, which has no HTTP address to host a target on. The"
          + " adapter fails to load: use the http transport, or remove hosted.",
        path: [...path, "files", "uploads", "hosted"],
      });
    }
  }
  return results;
}

/** Whether an authentication is one a client cannot resend to a hosted target. */
function notResent(authentication) {
  if (!authentication || typeof authentication !== "object") {
    return false;
  }
  if (authentication.type === "digest") {
    return true;
  }
  return authentication.type === "apikey"
    && String(authentication.placement || "header").toLowerCase() !== "query";
}

function checkCredential(model, hosted) {
  const results = [];
  for (const { adapter, path } of model.adapters) {
    const files = adapter.files;
    if (!files || typeof files !== "object" || !notResent(adapter.authentication)) {
      continue;
    }
    const hostsUploads = !!(files.uploads && files.uploads.hosted === true);
    if (hosted !== hostsUploads) {
      continue;
    }
    results.push({
      message: hosted
        ? "MCP adapter '" + adapter.namespace + "' hosts uploads (files.uploads.hosted) behind"
          + " an apikey in a header or digest authentication, which a client cannot resend to"
          + " a hosted target (it resends the Authorization header and the query string"
          + " only). The adapter fails to load: use none, bearer, basic, oauth2 or an apikey"
          + " in the query, or remove hosted."
        : "MCP adapter '" + adapter.namespace + "' declares files behind an apikey in a header"
          + " or digest authentication, which a client cannot resend to a hosted link: binary"
          + " results stay inline (presigned URLs still become downloads).",
      path: [...path, "authentication"],
    });
  }
  return results;
}

/**
 * The consumed MCP tools and the flows that may ask the caller for input, as the engine decides
 * (`Elicitation.mayAsk`): a consumed tool declared `mayElicit`, `maySample` or `mayListRoots:
 * true`, and a flow that has an
 * `elicit` step or calls, with its `call:` or a `call` step, a tool or flow that may ask, at any
 * depth. Same rule as `buildSafety` in durability.js; each rule file stands alone, so it is
 * written again here.
 */
function buildAsks(model) {
  const asks = new Set(); // "ns.tool" and "ns.flow" that may ask
  for (const [namespace, consumed] of model.consumes) {
    if (consumed.type === "mcp") {
      for (const [toolKey, tool] of entries(consumed.tools)) {
        if (tool && (tool.mayElicit === true || tool.maySample === true
          || tool.mayListRoots === true)) {
          asks.add(namespace + "." + toolKey);
        }
      }
    }
  }
  // Iterate to a fixed point: each pass adds a flow or stops, so a cycle of calls ends
  let added = true;
  while (added) {
    added = false;
    for (const [name, { flow }] of model.flows) {
      if (!asks.has(name) && mayAsk(flow, asks)) {
        asks.add(name);
        added = true;
      }
    }
  }
  return asks;
}

/** Whether a unit (flow or tool) asks: a singleton `call:` or a step that may ask. */
function mayAsk(unit, asks) {
  const target = unit.call && typeof unit.call === "object" ? unit.call.operation : unit.call;
  if (typeof target === "string" && asks.has(target)) {
    return true;
  }
  return hasElicit(unit.steps, asks);
}

/**
 * Whether a node holds a step that asks: `type: elicit`, `sample` or `roots`, or a `call` step
 * whose `what` may ask.
 */
function hasElicit(node, asks) {
  if (!node || typeof node !== "object") {
    return false;
  }
  if (node.type === "elicit" || node.type === "sample" || node.type === "roots") {
    return true;
  }
  if (node.type === "call" && typeof node.what === "string" && asks.has(node.what)) {
    return true;
  }
  return entries(node).some(([, value]) => hasElicit(value, asks));
}

function checkUploadElicit(model) {
  const results = [];
  const asks = buildAsks(model);
  for (const { adapter, path } of model.adapters) {
    const hosted = !!(adapter.files && adapter.files.uploads
      && adapter.files.uploads.hosted === true);
    for (const [toolKey, tool] of entries(adapter.tools)) {
      if (!tool) {
        continue;
      }
      const flow = typeof tool.ref === "string" ? model.flows.get(tool.ref) : null;
      const presigned = !!(flow && flow.flow.upload);
      const takes = takesFile(tool, adapter) || (flow && takesFile(flow.flow, flow.owner));
      if (!presigned && !(hosted && takes)) {
        continue;
      }
      if (mayAsk(tool, asks) || (flow && asks.has(tool.ref))) {
        results.push({
          message: "MCP tool '" + toolKey + "' takes files out of band and may ask for input"
            + " (elicit): the upload retry runs the tool directly and cannot also carry the"
            + " answers to questions. The adapter fails to load: take the files inline, or"
            + " do not ask.",
          path: [...path, "tools", toolKey],
        });
      }
    }
  }
  return results;
}

function checkNeedsFiles(model, download) {
  const results = [];
  for (const { adapter, path } of model.adapters) {
    if (adapter.files && typeof adapter.files === "object") {
      continue;
    }
    for (const [toolKey, tool] of entries(adapter.tools)) {
      if (!tool) {
        continue;
      }
      const flow = typeof tool.ref === "string" ? model.flows.get(tool.ref) : null;
      if (download ? !!tool.download
        : takesFile(tool, adapter) || (flow && takesFile(flow.flow, flow.owner))) {
        results.push({
          message: "MCP tool '" + toolKey + "' " + (download ? "declares download"
            : "takes a file (type: file)") + " but adapter '" + adapter.namespace
            + "' has no files block: the adapter fails to load. Add files: {} to the exposes"
            + " block to opt into the experimental files extension.",
          path: [...path, "tools", toolKey],
        });
      }
    }
  }
  return results;
}

function checkUploadTakesFile(model) {
  const results = [];
  for (const { name, flow, path, owner } of model.flows.values()) {
    if (flow.upload && typeof flow.upload === "object" && !takesFile(flow, owner)) {
      results.push({
        message: "Flow '" + name + "' declares upload but takes no file (type: file): the"
          + " flow fails to load. Declare a file input, or remove upload.",
        path: [...path, "upload"],
      });
    }
  }
  return results;
}

function checkUploadAcceptPeek(model) {
  const results = [];
  for (const { name, flow, path, owner } of model.flows.values()) {
    const upload = flow.upload;
    if (!upload || typeof upload !== "object") {
      continue;
    }
    const verify = upload.verify && typeof upload.verify === "object" ? upload.verify : {};
    if (verify.peek && typeof verify.peek === "object") {
      continue;
    }
    const sets = owner && owner.definitions && owner.definitions.inputParameterSets;
    const inputs = entries(flow.inputParameters).map(([, input]) => input);
    for (const setName of asArray(flow.inputParameterSets)) {
      if (typeof setName === "string" && sets && typeof sets === "object") {
        inputs.push(...entries(sets[setName]).map(([, input]) => input));
      }
    }
    if (inputs.some((input) => isFile(input) && present(input.accept))) {
      results.push({
        message: "Flow '" + name + "' declares upload and a file input with accept, but its"
          + " upload.verify has no peek call: Ikanos cannot read the leading bytes of the"
          + " stored object to check them against accept (a client labels its own file). The"
          + " flow fails to load: add verify.peek, a ranged GET of the first bytes.",
        path: [...path, "upload", "verify"],
      });
    }
  }
  return results;
}

// ── helpers ──────────────────────────────────────────────────────────

function split(ref) {
  if (typeof ref !== "string") {
    return null;
  }
  const dot = ref.indexOf(".");
  if (dot <= 0 || dot === ref.length - 1) {
    return null;
  }
  return { namespace: ref.substring(0, dot), name: ref.substring(dot + 1) };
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
