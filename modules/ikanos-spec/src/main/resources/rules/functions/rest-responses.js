/**
 * Spectral custom function: rest-responses
 *
 * Checks the declared `responses` of exposed REST operations that select
 * their answer from the operation's result (#1546): a response with `when`,
 * its own body (`outputParameters`, `mappings`) or `headers`. A response with
 * none of these is documentation and export only, and an operation whose
 * responses have none of them is not checked. `functionOptions.check` picks
 * the rule:
 *
 * - `default` (`ikanos-rest-response-default`): at most one `2xx` or `3xx`
 *   response has no `when` (the default), and a `4xx` or `5xx` response
 *   without `when`, which is never selected, has neither a body nor headers.
 * - `header-status` (`ikanos-rest-response-header-status`): `Location` only
 *   on `201`, `202` and `3xx`; `Retry-After` only on `429`, `503` and `3xx`.
 * - `binary` (`ikanos-rest-response-when-not-binary`): an operation that
 *   answers binary content (a `binary: true` media type, or
 *   `responseBinary`), or that declares `download` (which already picks its
 *   answer: a 303 to the file URL, or the output as it is), does not select
 *   its answer.
 *
 * The engine checks the same when the capability loads, and also that each
 * `when` compiles as CEL, which this ruleset cannot.
 */
export default function restResponses(targetVal, opts) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  const check = opts && opts.check;
  const results = [];
  scan(targetVal.exposes, ["exposes"], check, results);
  if (isObject(targetVal.capability)) {
    scan(targetVal.capability.exposes, ["capability", "exposes"], check, results);
  }
  return results;
}

function scan(exposes, basePath, check, results) {
  if (!Array.isArray(exposes)) {
    return;
  }
  exposes.forEach((adapter, index) => {
    if (!isObject(adapter) || adapter.type !== "rest") {
      return;
    }
    for (const [resKey, resource] of entries(adapter.resources)) {
      if (!isObject(resource)) {
        continue;
      }
      for (const [opKey, operation] of entries(resource.operations)) {
        if (!isObject(operation) || !isObject(operation.responses)
            || !selectsAnswer(operation.responses)) {
          continue;
        }
        const path = [...basePath, index, "resources", resKey, "operations", opKey];
        const where = "REST operation '" + (operation.method || "GET") + " "
          + (resource.path || "") + "'";
        if (check === "default") {
          checkDefault(operation.responses, path, where, results);
        } else if (check === "header-status") {
          checkHeaders(operation.responses, path, where, results);
        } else if (check === "binary") {
          checkBinary(operation, path, where, results);
        }
      }
    }
  });
}

/** Whether a response takes part in selecting the answer. */
function selects(response) {
  return isObject(response) && (response.when !== undefined
    || nonEmpty(response.outputParameters) || nonEmpty(response.mappings)
    || nonEmpty(response.headers));
}

function selectsAnswer(responses) {
  return Object.values(responses).some(selects);
}

function isSuccess(code) {
  return code.startsWith("2") || code.startsWith("3");
}

function checkDefault(responses, path, where, results) {
  const defaults = [];
  for (const [code, response] of Object.entries(responses)) {
    if (!isObject(response) || response.when !== undefined) {
      continue;
    }
    if (isSuccess(code) && /^[2-5][0-9]{2}$/.test(code)) {
      defaults.push(code);
    } else if (selects(response)) {
      results.push({
        message: "Response '" + code + "' of " + where + " has no 'when', so it is never"
          + " selected: only a 2xx or 3xx response without 'when' is the default. Add a"
          + " 'when', or remove its body and headers.",
        path: [...path, "responses", code],
      });
    }
  }
  if (defaults.length > 1) {
    results.push({
      message: where + " has more than one 2xx or 3xx response without 'when' ("
        + defaults.join(", ") + "): at most one can be the default. Add a 'when' to the"
        + " others.",
      path: [...path, "responses"],
    });
  }
}

function checkHeaders(responses, path, where, results) {
  for (const [code, response] of Object.entries(responses)) {
    if (!isObject(response) || !isObject(response.headers)) {
      continue;
    }
    const redirect = code.startsWith("3");
    if (response.headers.Location !== undefined
        && !redirect && code !== "201" && code !== "202") {
      results.push({
        message: "Response '" + code + "' of " + where + " sets Location, which is only for a"
          + " 201, a 202 or a 3xx answer.",
        path: [...path, "responses", code, "headers", "Location"],
      });
    }
    if (response.headers["Retry-After"] !== undefined
        && !redirect && code !== "429" && code !== "503") {
      results.push({
        message: "Response '" + code + "' of " + where + " sets Retry-After, which is only for"
          + " a 429, a 503 or a 3xx answer.",
        path: [...path, "responses", code, "headers", "Retry-After"],
      });
    }
  }
}

function checkBinary(operation, path, where, results) {
  if (isObject(operation.download)) {
    results.push({
      message: where + " declares download, which already picks its answer (a 303 to the"
        + " file URL, or the output as it is), so it cannot select its answer: remove 'when',"
        + " the response body and the headers from its responses.",
      path: [...path, "responses"],
    });
    return;
  }
  const binary = isObject(operation.responseBinary)
    || Object.values(operation.responses).some((response) => isObject(response)
      && isObject(response.content)
      && Object.values(response.content).some((media) => isObject(media)
        && media.binary === true));
  if (binary) {
    results.push({
      message: where + " answers binary content, so it cannot select its answer: remove"
        + " 'when', the response body and the headers from its responses.",
      path: [...path, "responses"],
    });
  }
}

function nonEmpty(value) {
  if (Array.isArray(value)) {
    return value.length > 0;
  }
  return isObject(value) && Object.keys(value).length > 0;
}

function isObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function entries(collection) {
  if (Array.isArray(collection)) {
    return collection.map((value, i) => [i, value]);
  }
  if (isObject(collection)) {
    return Object.entries(collection);
  }
  return [];
}
