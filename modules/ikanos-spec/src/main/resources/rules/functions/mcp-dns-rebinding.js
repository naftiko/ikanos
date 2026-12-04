/**
 * Polychro rule function: mcp-dns-rebinding
 *
 * Flags an HTTP MCP adapter that listens beyond loopback and declares neither `allowedHosts`
 * nor `allowedOrigins` (issue #1209). Such an adapter accepts any `Host` and `Origin`, so a web
 * page whose name resolves to the adapter's address can call it from a visitor's browser (DNS
 * rebinding). An adapter bound to loopback is protected by default: the engine then accepts
 * only loopback `Host` and `Origin` values.
 *
 * Addresses are read as the engine reads them (`HostOriginPolicy.isLoopback`) and as the
 * `mcp-trust-networks` function does: an omitted address is localhost, and a host name other
 * than `localhost` is never loopback. Polychro loads each function file on its own, so the
 * check is repeated here rather than imported.
 */
export default function mcpDnsRebinding(adapter) {
  if (!adapter || typeof adapter !== "object" || adapter.transport === "stdio") {
    return;
  }
  if (adapter.allowedHosts !== undefined || adapter.allowedOrigins !== undefined) {
    return;
  }
  if (isLoopbackAddress(adapter.address)) {
    return;
  }
  return [
    {
      message: `MCP adapter listens on '${adapter.address}' and accepts any Host and Origin, `
        + "so a web page can reach it through a visitor's browser (DNS rebinding). Declare "
        + "'allowedHosts' with the names clients use, and 'allowedOrigins' with the origins of "
        + "browser-based clients.",
      path: ["address"],
    },
  ];
}

/** localhost, an IPv4 literal in 127.0.0.0/8, or ::1 in any spelling (IPv4-mapped included). */
function isLoopbackAddress(address) {
  if (address === undefined || address === null) {
    return true;
  }
  const value = String(address).replace(/^\[|\]$/g, "").toLowerCase();
  if (value === "localhost") {
    return true;
  }
  if (/^127\.\d{1,3}\.\d{1,3}\.\d{1,3}$/.test(value)) {
    return value.split(".").every((part) => Number(part) <= 255);
  }
  if (!value.includes(":")) {
    return false;
  }
  const mapped = /^(?:0{1,4}:){0,5}:?(?:0{0,4}:)?ffff:(127\.\d{1,3}\.\d{1,3}\.\d{1,3})$/
    .exec(value);
  if (mapped) {
    return isLoopbackAddress(mapped[1]);
  }
  const groups = expandIpv6(value);
  return groups !== null && groups.slice(0, 7).every((g) => g === 0) && groups[7] === 1;
}

/** The eight 16-bit groups of an IPv6 literal without a dotted tail, or null. */
function expandIpv6(value) {
  const halves = value.split("::");
  if (halves.length > 2) {
    return null;
  }
  const head = halves[0] ? halves[0].split(":") : [];
  const tail = halves.length === 2 && halves[1] ? halves[1].split(":") : [];
  const missing = 8 - head.length - tail.length;
  if (missing < 0 || (halves.length === 1 && missing !== 0)) {
    return null;
  }
  const groups = [...head, ...Array(missing).fill("0"), ...tail];
  if (!groups.every((g) => /^[0-9a-f]{1,4}$/.test(g))) {
    return null;
  }
  return groups.map((g) => parseInt(g, 16));
}
