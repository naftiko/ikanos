/**
 * Polychro rule function: flow-steps-structure
 *
 * The structural checks of nested flow steps that the engine makes when a
 * capability loads (StepGuardValidator) and the JSON Schema cannot express: a
 * step position is a `oneOf` of step types, so where a type may appear, or what
 * a track may read, is out of its reach. Each rule selects one check with
 * `functionOptions.check`:
 *
 *   - "sequence":       a `sequence` written as a step of a list; it is only
 *                       allowed as a track of a `parallel` step, the `do` of a
 *                       `forEach` or a path (`then`, `else`) of a `choice`.
 *   - "end":            an `end` inside a parallel track or a forEach `do`,
 *                       choice paths nested in either included: it would end
 *                       only its track or the current item.
 *   - "elicit":         an `elicit`, `sample` or `roots` inside a parallel track, a forEach `do` or
 *                       a choice path, where questions are not supported.
 *   - "track-names":    a track named like a step of its list, like a track of
 *                       another parallel step of that list, or like a track of
 *                       an enclosing parallel step (which runs at the same time).
 *   - "sibling-reads":  a step of a track that reads another track of its group
 *                       (or of an enclosing group) through its `with` values
 *                       (nested values included), a script's `with`, or a
 *                       lookup's `index` or `lookupValue`.
 *   - "depth":          parallel, forEach and choice steps nested more than 3
 *                       levels deep (warning).
 *   - "foreach-limit":  a `forEach` whose `items` reads an earlier step's
 *                       result with no `limit` (warning).
 *   - "reserved-names": the name `outcome`, which the step outcomes
 *                       (`outcome.<step>`) use, given to an input or a `with`
 *                       key of a unit with steps (for a REST operation, an
 *                       input of its resource too), to a step or to a
 *                       `sequence` track; and a forEach `as` of `outcome`
 *                       or `auth`.
 *   - "unreachable":    the first step after an unguarded `end` of its list,
 *                       which never runs (warning).
 *
 * Every `steps` list of a tool, a resource, an operation or a flow is walked,
 * and each nested list (a track, a `sequence`, a `do`, a path) with what holds
 * it. As in the engine, the walk of a list stops at the step after an
 * unguarded `end`: the steps that never run are not checked. The CEL checks of guards (parsing, dashed names, outcomes, sibling reads
 * through a guard) stay in the engine and `ikanos validate`, which parse CEL.
 */

const STEP_TYPES = new Set([
  "call", "lookup", "script", "elicit", "sample", "roots", "end", "parallel", "sequence",
  "forEach", "choice",
]);
/** The steps that ask the caller, which a track, a forEach do or a choice path cannot hold. */
const ASKING = new Set(["elicit", "sample", "roots"]);
const MAX_NESTING = 3;
/** The root of the step outcomes (outcome.<step>), which nothing else may be named. */
const RESERVED_OUTCOME = "outcome";
/** The root of the caller's claims, which a forEach item may not be named either. */
const RESERVED_AUTH = "auth";

function isObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function isStep(value) {
  return isObject(value) && typeof value.type === "string" && STEP_TYPES.has(value.type);
}

function isStepList(value) {
  return Array.isArray(value) && value.length > 0 && value.every(isStep);
}

/** A name and its snake form, as guards and templates may read a dashed name. */
function addName(names, name) {
  if (typeof name === "string" && name.length > 0) {
    names.add(name);
    names.add(name.replace(/-/g, "_"));
  }
}

function escapeRegExp(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

/**
 * Whether a value reads `name`: as a template ({{name}}, {{name.field}}, a
 * section or an unescaped tag), as a qualified name (namespace.name) or as a
 * JSONPath ($.name).
 */
function readsValue(value, name) {
  const quoted = escapeRegExp(name);
  // `quoted` is `name` run through escapeRegExp, so it matches literally.
  // nosemgrep: javascript.lang.security.audit.detect-non-literal-regexp.detect-non-literal-regexp
  return new RegExp("\\{\\{[#^&{]?\\s*" + quoted + "(\\.|\\s*\\})").test(value)
    // nosemgrep: javascript.lang.security.audit.detect-non-literal-regexp.detect-non-literal-regexp
    || new RegExp("^\\s*[A-Za-z0-9_-]+\\." + quoted + "(\\.|\\[|\\s*$)").test(value)
    // nosemgrep: javascript.lang.security.audit.detect-non-literal-regexp.detect-non-literal-regexp
    || new RegExp("^\\s*\\$\\." + quoted + "(\\.|\\[|\\s*$)").test(value);
}

function collectStrings(value, strings) {
  if (typeof value === "string") {
    strings.push(value);
  } else if (Array.isArray(value)) {
    value.forEach((item) => collectStrings(item, strings));
  } else if (isObject(value)) {
    Object.keys(value).forEach((key) => collectStrings(value[key], strings));
  }
}

function sameAsSibling(name, siblings) {
  for (const sibling of siblings) {
    if (sibling === name || sibling.replace(/-/g, "_") === name) {
      return true;
    }
  }
  return false;
}

/**
 * The top-level names a forEach's `items` reads: the first segment of a bare
 * name, or the identifiers of a CEL expression that are not a field (after a
 * dot), a function (before a parenthesis) or inside a string literal.
 */
function namesRead(expression) {
  const names = new Set();
  if (typeof expression !== "string") {
    return names;
  }
  const text = expression.trim();
  if (/^[A-Za-z0-9_][A-Za-z0-9_:-]*(\.[A-Za-z0-9_][A-Za-z0-9_:-]*)*$/.test(text)) {
    names.add(text.split(".")[0]);
    return names;
  }
  const code = text.replace(/"(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'/g, "''");
  const identifier = /[A-Za-z_][A-Za-z0-9_]*/g;
  let match;
  while ((match = identifier.exec(code)) !== null) {
    const before = code.slice(0, match.index).trimEnd();
    const after = code.slice(match.index + match[0].length).trimStart();
    if (!before.endsWith(".") && !after.startsWith("(")) {
      names.add(match[0]);
    }
  }
  return names;
}

/**
 * Walks a step list.
 *
 * ctx.depth     how many parallel, forEach and choice steps hold the list
 * ctx.noEnd     "track" or "do" where an end would end only a track or an item
 * ctx.siblings  in a track, the other tracks running at the same time
 * ctx.outputs   the earlier steps and tracks whose result the list can read
 * single        for a one-step body (a track, a do, a path), where that step is
 */
function visit(steps, path, ctx, check, results, single) {
  if (!Array.isArray(steps)) {
    return;
  }
  const stepNames = new Set();
  steps.forEach((step) => {
    if (isStep(step) && typeof step.name === "string") {
      stepNames.add(step.name);
    }
  });
  const trackOwners = new Map();
  const outputs = new Set(ctx.outputs);
  let endedBy = null;
  for (let index = 0; index < steps.length; index++) {
    const step = steps[index];
    if (!isStep(step)) {
      continue;
    }
    const here = single !== undefined ? single : path.concat(index);
    const name = typeof step.name === "string" ? step.name : "(unnamed)";
    if (endedBy !== null) {
      // The engine warns once and checks nothing after an unguarded end: neither does this
      if (check === "unreachable") {
        results.push({
          message: "Step '" + name + "' never runs: step '" + endedBy + "' before it always"
            + " ends the flow. Guard that step with onlyIf.",
          path: here,
        });
      }
      break;
    }
    if (check === "reserved-names" && step.name === RESERVED_OUTCOME) {
      results.push({
        message: "Step '" + name + "' is named '" + RESERVED_OUTCOME + "', which is reserved"
          + " for the outcomes of the steps (" + RESERVED_OUTCOME + ".<step>). Rename it.",
        path: here.concat("name"),
      });
    }
    if (check === "sequence" && step.type === "sequence") {
      results.push({
        message: "Step '" + name + "' is a sequence, which is only allowed as a track of a"
          + " parallel step, the do of a forEach step or a path of a choice.",
        path: here.concat("type"),
      });
    }
    if (check === "end" && step.type === "end" && ctx.noEnd === "track") {
      results.push({
        message: "Step '" + name + "' ends the flow from inside a parallel track, where it"
          + " would end only its track. End the flow after the parallel step.",
        path: here.concat("type"),
      });
    } else if (check === "end" && step.type === "end" && ctx.noEnd === "do") {
      results.push({
        message: "Step '" + name + "' ends the flow from inside a do, where it would end only"
          + " the current item. End the flow after the forEach step.",
        path: here.concat("type"),
      });
    }
    if (check === "elicit" && ASKING.has(step.type) && ctx.depth > 0) {
      results.push({
        message: "Step '" + name + "' asks the caller from inside a parallel track, a forEach"
          + " step or a choice, where questions are not supported. Ask before that step.",
        path: here.concat("type"),
      });
    }
    if (check === "track-names" && typeof step.name === "string"
        && sameAsSibling(step.name, ctx.siblings)) {
      results.push({
        message: "Step '" + name + "' has the name of a track of an enclosing parallel step,"
          + " which runs at the same time: rename one, so that reading it is not taken for"
          + " reading that track.",
        path: here.concat("name"),
      });
    }
    if (check === "sibling-reads" && ctx.siblings.size > 0) {
      checkSiblingReads(step, here, ctx.siblings, results);
    }
    if (step.type === "parallel" && Array.isArray(step.tracks)) {
      visitTracks(step, here, stepNames, trackOwners, ctx, outputs, check, results);
    }
    if (step.type === "forEach") {
      visitForEach(step, here, ctx, outputs, check, results);
    }
    if (step.type === "choice") {
      ["then", "else"].forEach((key) => {
        const branch = step[key];
        if (!isStep(branch)) {
          return;
        }
        const depth = ctx.depth + 1;
        if (check === "depth" && depth > MAX_NESTING) {
          results.push({
            message: "Path '" + key + "' of step '" + name + "' is nested more than "
              + MAX_NESTING + " levels deep (parallel steps, forEach steps and choices),"
              + " which makes the flow hard to read and to trace.",
            path: here.concat(key),
          });
        }
        // An end in a path ends the flow, unless the choice is where an end may not be
        const inner = { depth, noEnd: ctx.noEnd, siblings: ctx.siblings, outputs };
        if (branch.type === "sequence") {
          visit(branch.steps, here.concat(key, "steps"), inner, check, results);
        } else {
          visit([branch], null, inner, check, results, here.concat(key));
        }
      });
    }
    if (step.type === "end" && (step.onlyIf === undefined || step.onlyIf === null)) {
      endedBy = name;
    }
    addName(outputs, step.name);
  }
}

function visitTracks(parallel, here, stepNames, trackOwners, ctx, outputs, check, results) {
  const trackNames = parallel.tracks
    .filter((track) => isStep(track) && typeof track.name === "string")
    .map((track) => track.name);
  parallel.tracks.forEach((track, index) => {
    if (!isStep(track)) {
      return;
    }
    const at = here.concat("tracks", index);
    const name = typeof track.name === "string" ? track.name : null;
    if (check === "track-names" && name !== null) {
      if (stepNames.has(name)) {
        results.push({
          message: "Track '" + name + "' of parallel step '" + parallel.name + "' has the name"
            + " of a step of the same list: the steps after it read the track's output under"
            + " its name. Rename one.",
          path: at.concat("name"),
        });
      }
      const owner = trackOwners.get(name);
      if (owner !== undefined && owner !== parallel.name) {
        results.push({
          message: "Track '" + name + "' of parallel step '" + parallel.name + "' has the name"
            + " of a track of parallel step '" + owner + "': the steps after them read each"
            + " track under its name. Rename one.",
          path: at.concat("name"),
        });
      } else if (owner === undefined) {
        trackOwners.set(name, parallel.name);
      }
    }
    // A group nested in a track runs while the tracks of the enclosing group do
    const others = new Set(ctx.siblings);
    trackNames.forEach((other) => {
      if (other !== name) {
        others.add(other);
      }
    });
    const depth = ctx.depth + 1;
    if (check === "depth" && depth > MAX_NESTING) {
      results.push({
        message: "Track '" + (name || "(unnamed)") + "' of parallel step '" + parallel.name
          + "' is nested more than " + MAX_NESTING + " levels deep (parallel steps, forEach"
          + " steps and choices), which makes the flow hard to read and to trace.",
        path: at,
      });
    }
    const inner = { depth, noEnd: "track", siblings: others, outputs: new Set(outputs) };
    if (track.type === "sequence") {
      // A one-step track is checked as its step; a sequence's own name only here
      if (check === "reserved-names" && name === RESERVED_OUTCOME) {
        results.push({
          message: "Track '" + name + "' of parallel step '" + parallel.name + "' is named '"
            + RESERVED_OUTCOME + "', which is reserved for the outcomes of the steps ("
            + RESERVED_OUTCOME + ".<step>): its output would replace them. Rename it.",
          path: at.concat("name"),
        });
      }
      if (check === "track-names" && name !== null && sameAsSibling(name, ctx.siblings)) {
        results.push({
          message: "Track '" + name + "' has the name of a track of an enclosing parallel"
            + " step, which runs at the same time: rename one, so that reading it is not"
            + " taken for reading that track.",
          path: at.concat("name"),
        });
      }
      visit(track.steps, at.concat("steps"), inner, check, results);
    } else {
      // A one-step track is checked as a list of that step, at its own place
      visit([track], null, inner, check, results, at);
    }
  });
  trackNames.forEach((track) => addName(outputs, track));
}

function visitForEach(forEach, here, ctx, outputs, check, results) {
  const name = typeof forEach.name === "string" ? forEach.name : "(unnamed)";
  if (check === "foreach-limit" && forEach.limit === undefined) {
    const overAStep = Array.from(namesRead(forEach.items)).some((read) => outputs.has(read));
    if (overAStep) {
      results.push({
        message: "Step '" + name + "' runs over the result of a step with no limit: a long"
          + " list makes the call slow. Set 'limit', or bind it to an input.",
        path: here.concat("items"),
      });
    }
  }
  if (check === "reserved-names"
      && (forEach.as === RESERVED_OUTCOME || forEach.as === RESERVED_AUTH)) {
    results.push({
      message: "Step '" + name + "' names its item '" + forEach.as + "', which is reserved ("
        + RESERVED_OUTCOME + ".<step> for the outcomes, " + RESERVED_AUTH + " for the caller's"
        + " claims). Choose another 'as'.",
      path: here.concat("as"),
    });
  }
  const body = forEach.do;
  if (!isStep(body)) {
    return;
  }
  const depth = ctx.depth + 1;
  if (check === "depth" && depth > MAX_NESTING) {
    results.push({
      message: "The do of step '" + name + "' is nested more than " + MAX_NESTING + " levels"
        + " deep (parallel steps, forEach steps and choices), which makes the flow hard to read"
        + " and to trace.",
      path: here.concat("do"),
    });
  }
  // The item is a declared name, not a step's result: it shadows a step of that name
  const inner = new Set(outputs);
  const item = typeof forEach.as === "string" ? forEach.as : "item";
  inner.delete(item);
  inner.delete(item.replace(/-/g, "_"));
  const bodyCtx = { depth, noEnd: "do", siblings: ctx.siblings, outputs: inner };
  if (body.type === "sequence") {
    visit(body.steps, here.concat("do", "steps"), bodyCtx, check, results);
  } else {
    visit([body], null, bodyCtx, check, results, here.concat("do"));
  }
}

/**
 * Refuses a read of a sibling track: in a call's or a script's `with` (nested
 * values included), or a lookup's `index` or `lookupValue`.
 */
function checkSiblingReads(step, here, siblings, results) {
  const values = [];
  if (step.type === "call" || step.type === "script") {
    collectStrings(step.with, values);
  }
  const index = step.type === "lookup" && typeof step.index === "string" ? step.index : null;
  if (step.type === "lookup") {
    collectStrings(step.lookupValue, values);
  }
  for (const sibling of siblings) {
    if ((index !== null && (index.trim() === sibling || readsValue(index, sibling)))
        || values.some((value) => readsValue(value, sibling))) {
      results.push({
        message: "Step '" + (step.name || "(unnamed)") + "' reads track '" + sibling
          + "', which runs at the same time: a track sees only the steps before its parallel"
          + " step.",
        path: here,
      });
    }
  }
}

/**
 * The inputs and `with` keys of a unit with steps that use the reserved name
 * `outcome`, each with where it is: its own, and for a REST operation those
 * of its resource.
 */
function reservedInputs(unit, path, resource, resourcePath) {
  const found = [];
  const inputsNamed = (inputs, at) => {
    if (isObject(inputs) && Object.prototype.hasOwnProperty.call(inputs, RESERVED_OUTCOME)) {
      found.push(at.concat(RESERVED_OUTCOME));
    } else if (Array.isArray(inputs)) {
      inputs.forEach((input, index) => {
        if (isObject(input) && input.name === RESERVED_OUTCOME) {
          found.push(at.concat(index, "name"));
        }
      });
    }
  };
  inputsNamed(unit.inputParameters, path.concat("inputParameters"));
  if (isObject(unit.with) && Object.prototype.hasOwnProperty.call(unit.with, RESERVED_OUTCOME)) {
    found.push(path.concat("with", RESERVED_OUTCOME));
  }
  if (resource !== null) {
    inputsNamed(resource.inputParameters, resourcePath.concat("inputParameters"));
  }
  return found;
}

/**
 * With no mappings, a tool, a REST operation or a flow answers the result of
 * its last step that ran, so a skipped last step answers the result of the
 * step before it. Reports the `onlyIf` of the last step that is not an `end`,
 * as StepGuardValidator does: an `end` answers what the steps before it
 * gathered, run or skipped, so it is never reported itself, and a step skipped
 * before it leaves the answer to the step before that one too. Not in an MCP
 * resource (its `uri` tells it apart), which has no mappings to choose its
 * answer.
 */
function guardedLastStep(unit, steps, path, results) {
  let index = steps.length - 1;
  while (index >= 0 && isStep(steps[index]) && steps[index].type === "end") {
    index--;
  }
  const last = steps[index];
  const mapped = Array.isArray(unit.mappings) && unit.mappings.length > 0;
  if (mapped || typeof unit.uri === "string" || !isStep(last)
      || last.onlyIf === undefined || last.onlyIf === null) {
    return;
  }
  results.push({
    message: "The last step '" + (last.name || "(unnamed)") + "' has an onlyIf and its unit has"
      + " no mappings: when the step is skipped, the answer is the result of the last step"
      + " that ran. Declare mappings to choose the answer.",
    path: path.concat(index, "onlyIf"),
  });
}

/**
 * The step lists of the document that no step holds: tools, resources,
 * operations, flows. `resource` is the REST resource that holds the
 * operations being walked, whose inputs its operations read too.
 */
function walk(node, path, check, results, resource, resourcePath) {
  if (Array.isArray(node)) {
    node.forEach((item, index) => walk(item, path.concat(index), check, results, resource,
      resourcePath));
    return;
  }
  if (!isObject(node) || isStep(node)) {
    return;
  }
  for (const key of Object.keys(node)) {
    const value = node[key];
    if (key === "steps" && isStepList(value)) {
      if (check === "reserved-names") {
        reservedInputs(node, path, resource, resourcePath).forEach((at) => {
          results.push({
            message: "An input or a 'with' key of a unit with steps is named '"
              + RESERVED_OUTCOME + "', which is reserved for the outcomes of the steps ("
              + RESERVED_OUTCOME + ".<step>). Rename it.",
            path: at,
          });
        });
      }
      if (check === "guarded-last-step") {
        guardedLastStep(node, value, path.concat(key), results);
      }
      visit(value, path.concat(key), { depth: 0, noEnd: null, siblings: new Set(),
        outputs: new Set() }, check, results);
    } else if (key === "operations") {
      walk(value, path.concat(key), check, results, node, path);
    } else {
      walk(value, path.concat(key), check, results, resource, resourcePath);
    }
  }
}

export default function flowStepsStructure(targetVal, options) {
  if (!isObject(targetVal)) {
    return;
  }
  const check = options && options.check;
  const results = [];
  walk(targetVal, [], check, results, null, null);
  return results;
}
