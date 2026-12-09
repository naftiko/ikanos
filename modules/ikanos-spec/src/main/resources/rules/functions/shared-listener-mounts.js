/**
 * Polychro rule function: shared-listener-mounts
 *
 * Exposed adapters on the same address and port share one listener and are routed by
 * `hosts`, then by `path` (issue #893). The engine refuses a capability whose mounts are
 * ambiguous; this rule reports the same problems at lint time:
 *
 * - two adapters on the same path of the same host (two adapters without `path` and
 *   `hosts` on one port included);
 * - a path nested inside another one on the same host, such as `/api` and `/api/v2`.
 *
 * Adapters without `hosts` answer on any host that no other adapter declares. A `hosts` entry written as a Mustache
 * expression is compared as written, since its value is only known at startup. The control
 * adapter is checked by `control-port-validation`, and MCP over stdio has no listener.
 *
 * With `options.check: tls`, it reports instead the adapters of one listener that declare
 * different `tls` blocks, or `tls` on only some of them (issue #744): one listener serves one
 * protocol with one certificate. Blocks are compared as written, as the engine does.
 */
export default function sharedListenerMounts(targetVal, options) {
  if (!targetVal || typeof targetVal !== "object") {
    return;
  }
  if (options && options.check === "tls") {
    return sharedListenerTls(targetVal);
  }

  const capability =
    targetVal.capability && typeof targetVal.capability === "object"
      ? targetVal.capability
      : {};
  const exposes = Array.isArray(capability.exposes) ? capability.exposes : [];

  // Map<listener, Map<host, Array<{ index, path, label }>>>
  const listeners = new Map();
  for (let i = 0; i < exposes.length; i += 1) {
    const adapter = exposes[i];
    if (!adapter || typeof adapter !== "object" || !adapter.port) continue;
    if (adapter.type === "control") continue;
    if (adapter.type === "mcp" && adapter.transport === "stdio") continue;

    const address =
      typeof adapter.address === "string" ? adapter.address.toLowerCase() : "localhost";
    const listener = address + ":" + adapter.port;
    const path = typeof adapter.path === "string" && adapter.path !== "/" ? adapter.path : "";
    const label =
      adapter.type + " adapter" + (adapter.namespace ? " '" + adapter.namespace + "'" : "");
    const hosts =
      Array.isArray(adapter.hosts) && adapter.hosts.length > 0
        ? adapter.hosts.map((h) => (typeof h === "string" ? h.toLowerCase() : String(h)))
        : ["*"];

    const byHost = listeners.get(listener) || new Map();
    for (const host of new Set(hosts)) {
      const mounts = byHost.get(host) || [];
      mounts.push({ index: i, path, label });
      byHost.set(host, mounts);
    }
    listeners.set(listener, byHost);
  }

  const results = [];
  const reported = new Set();
  for (const [listener, byHost] of listeners) {
    for (const [host, mounts] of byHost) {
      const where = (host === "*" ? "any host" : "host '" + host + "'") + " of " + listener;
      for (let a = 0; a < mounts.length; a += 1) {
        for (let b = a + 1; b < mounts.length; b += 1) {
          const first = mounts[a];
          const second = mounts[b];
          let message = null;
          if (first.path === second.path) {
            message =
              first.label +
              " and " +
              second.label +
              " are both mounted at path '" +
              (first.path || "/") +
              "' on " +
              where +
              ". Give each adapter a distinct 'path' or 'hosts'.";
          } else if (isNested(first.path, second.path) || isNested(second.path, first.path)) {
            message =
              first.label +
              " at path '" +
              (first.path || "/") +
              "' and " +
              second.label +
              " at path '" +
              (second.path || "/") +
              "' overlap on " +
              where +
              ". One path must not be a prefix of the other.";
          }
          const key = second.index + ":" + first.index;
          if (message && !reported.has(key)) {
            reported.add(key);
            results.push({ message, path: ["capability", "exposes", second.index] });
          }
        }
      }
    }
  }
  return results;
}

function isNested(outer, inner) {
  return outer !== "" && inner.startsWith(outer + "/");
}

function sharedListenerTls(doc) {
  const capability = doc.capability && typeof doc.capability === "object" ? doc.capability : {};
  const exposes = Array.isArray(capability.exposes) ? capability.exposes : [];
  // Map<listener, { index, label, tls }> of the first adapter seen on each listener
  const first = new Map();
  const results = [];
  for (let i = 0; i < exposes.length; i += 1) {
    const adapter = exposes[i];
    if (!adapter || typeof adapter !== "object" || !adapter.port) continue;
    if (adapter.type === "control") continue;
    if (adapter.type === "mcp" && adapter.transport === "stdio") continue;

    const address =
      typeof adapter.address === "string" ? adapter.address.toLowerCase() : "localhost";
    const listener = address + ":" + adapter.port;
    const label =
      adapter.type + " adapter" + (adapter.namespace ? " '" + adapter.namespace + "'" : "");
    const tls = canonicalTls(adapter.tls);
    const seen = first.get(listener);
    if (!seen) {
      first.set(listener, { label, tls });
    } else if (seen.tls !== tls) {
      results.push({
        message:
          seen.label + " and " + label + " share the listener " + listener + " but declare " +
          (seen.tls === null || tls === null ? "tls on only one of them" : "different tls blocks") +
          ". Declare the same tls block on every adapter of a listener, or move one to another port.",
        path: ["capability", "exposes", i, "tls"],
      });
    }
  }
  return results;
}

/**
 * A comparable form of a tls block, `null` when absent, as the engine compares them
 * (`ServerTlsSpec.equals`): minVersion defaults to 1.3 and clientCertificateRequired to true.
 */
function canonicalTls(tls) {
  if (!tls || typeof tls !== "object") {
    return null;
  }
  return JSON.stringify([
    tls.serverCertificate === undefined ? null : tls.serverCertificate,
    tls.serverPrivateKey === undefined ? null : tls.serverPrivateKey,
    tls.minVersion === undefined ? "1.3" : tls.minVersion,
    tls.namedGroups === undefined ? null : tls.namedGroups,
    tls.clientCertificateAuthorities === undefined ? null : tls.clientCertificateAuthorities,
    tls.clientCertificateRequired === undefined || tls.clientCertificateRequired === null
      ? true
      : tls.clientCertificateRequired,
  ]);
}
