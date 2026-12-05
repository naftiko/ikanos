/**
 * Polychro rule function: mcp-dns-rebinding
 *
 * Flags an HTTP MCP adapter that listens beyond loopback, declares no `allowedHosts`, and serves
 * something private on GET: download links (`files`) or a server card restricted to its callers
 * (`card.authenticated: true`) (issue #1209). Beyond loopback the engine accepts any `Host`
 * unless `allowedHosts` is declared, and a browser sends no `Origin` on a same-origin GET, so a
 * web page whose name resolves to the adapter's address (DNS rebinding) could read those through
 * a visitor's browser. Nothing else is at stake: the MCP endpoint answers GET with 405 without
 * `files`, a public card is served to every origin anyway, and the default `Origin` check
 * refuses a rebound POST. An adapter bound to loopback accepts only loopback `Host` values by
 * default.
 *
 * With `functionOptions.check: ipv6-literals`, it flags instead each `allowedHosts` or
 * `allowedOrigins` entry whose bracketed host is not an IPv6 address, such as `[1:2]`: the
 * schema pattern lets any hex, colon and dot through, and the engine refuses it at startup.
 *
 * Addresses are read as the engine reads them (`HostOriginPolicy.isLoopback`) and as the
 * `mcp-trust-networks` function does: an omitted address is localhost, and a host name other
 * than `localhost` is never loopback. Polychro loads each function file on its own, so the
 * parsing is copied below rather than imported.
 */
export default function mcpDnsRebinding(adapter, options) {
  if (!adapter || typeof adapter !== "object" || adapter.transport === "stdio") {
    return;
  }
  if (options && options.check === "ipv6-literals") {
    return invalidIpv6Literals(adapter);
  }
  if (adapter.allowedHosts !== undefined) {
    return;
  }
  if (isLoopbackAddress(adapter.address)) {
    return;
  }
  const served = [];
  if (adapter.files !== undefined && adapter.files !== null) {
    served.push("download links ('files')");
  }
  if (adapter.card && typeof adapter.card === "object" && adapter.card.authenticated === true) {
    served.push("a server card restricted to its callers ('card.authenticated')");
  }
  if (served.length === 0) {
    return;
  }
  return [
    {
      message: `MCP adapter listens on '${adapter.address}', accepts any Host, and serves `
        + `${served.join(" and ")} on GET, where a browser sends no Origin: a web page whose `
        + "name resolves to the adapter's address (DNS rebinding) could read them through a "
        + "visitor's browser. Declare 'allowedHosts' with the names clients use.",
      path: ["address"],
    },
  ];
}

/** Entries of either list whose `[...]` host does not parse as an IPv6 address. */
function invalidIpv6Literals(adapter) {
  const results = [];
  for (const field of ["allowedHosts", "allowedOrigins"]) {
    const entries = adapter[field];
    if (!Array.isArray(entries)) {
      continue;
    }
    entries.forEach((entry, index) => {
      const match = typeof entry === "string" ? /\[([^\]]*)\]/.exec(entry) : null;
      if (match && ipv6Bits(match[1]) === null) {
        results.push({
          message: `'${entry}' in '${field}' is not an IPv6 address in brackets, so the `
            + "engine refuses it at startup. Write a full IPv6 address, such as '[::1]'.",
          path: [field, index],
        });
      }
    });
  }
  return results;
}

// Copied from mcp-trust-networks.js: Polychro loads each function file on its own, and a
// named export there breaks its loading. Keep both copies in step.

/**
 * An omitted address defaults to localhost in the engine. Other values count as loopback only
 * when they are a full IPv4 literal in 127.0.0.0/8 or an IPv6 literal equal to ::1 (in any
 * spelling, IPv4-mapped 127.x.x.x included); a hostname such as 127.example.com does not.
 */
function isLoopbackAddress(address) {
  if (address === undefined || address === null) {
    return true;
  }
  const value = String(address).replace(/^\[|\]$/g, "").toLowerCase();
  if (value === "localhost") {
    return true;
  }
  if (!value.includes(":")) {
    const v4 = ipv4Bits(value);
    return v4 !== null && samePrefix(v4, ipv4Bits("127.0.0.0"), 8);
  }
  const v6 = ipv6Bits(value);
  if (v6 === null) {
    return false;
  }
  if (isIpv4Mapped(v6)) {
    return samePrefix(v6.slice(96), ipv4Bits("127.0.0.0"), 8);
  }
  return samePrefix(v6, ipv6Bits("::1"), 128);
}

function samePrefix(a, b, prefix) {
  for (let i = 0; i < prefix; i++) {
    if (a[i] !== b[i]) {
      return false;
    }
  }
  return true;
}

/** ::ffff:0:0/96 — 80 zero bits, then 16 one bits. */
function isIpv4Mapped(bits) {
  for (let i = 0; i < 96; i++) {
    if (bits[i] !== (i < 80 ? 0 : 1)) {
      return false;
    }
  }
  return true;
}

function ipv4Bits(address) {
  const parts = address.split(".");
  if (parts.length !== 4) {
    return null;
  }
  const bits = [];
  for (const part of parts) {
    const value = Number(part);
    if (!/^\d{1,3}$/.test(part) || value > 255) {
      return null;
    }
    for (let i = 7; i >= 0; i--) {
      bits.push((value >> i) & 1);
    }
  }
  return bits;
}

function ipv6Bits(address) {
  const halves = address.split("::");
  if (halves.length > 2) {
    return null;
  }
  const head = halves[0] ? halves[0].split(":") : [];
  const tail = halves.length === 2 && halves[1] ? halves[1].split(":") : [];
  const last = halves.length === 2 ? tail : head;
  if (last.length > 0 && last[last.length - 1].includes(".")) {
    // A dotted IPv4 tail (::ffff:10.0.0.1) stands for the last two 16-bit groups.
    const v4 = ipv4Bits(last.pop());
    if (!v4) {
      return null;
    }
    last.push(groupOf(v4.slice(0, 16)), groupOf(v4.slice(16)));
  }
  const missing = 8 - head.length - tail.length;
  if (missing < 0 || (halves.length === 1 && missing !== 0)) {
    return null;
  }
  const groups = [...head, ...Array(missing).fill("0"), ...tail];
  const bits = [];
  for (const group of groups) {
    if (!/^[0-9a-fA-F]{1,4}$/.test(group)) {
      return null;
    }
    const value = parseInt(group, 16);
    for (let i = 15; i >= 0; i--) {
      bits.push((value >> i) & 1);
    }
  }
  return bits;
}

function groupOf(bits) {
  return parseInt(bits.join(""), 2).toString(16);
}
