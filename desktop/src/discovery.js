"use strict";

const dgram = require("node:dgram");
const http = require("node:http");
const { normalizeHost, normalizePort } = require("./settings");

const SSDP_ADDRESS = "239.255.255.250";
const SSDP_PORT = 1900;
const SSDP_ST = "urn:myharmony-com:device:harmony:1";

const SSDP_MSEARCH_PAYLOAD = [
  "M-SEARCH * HTTP/1.1",
  `HOST: ${SSDP_ADDRESS}:${SSDP_PORT}`,
  'MAN: "ssdp:discover"',
  "MX: 2",
  `ST: ${SSDP_ST}`,
  "",
  "",
].join("\r\n");

function parseSsdpHeaders(text) {
  const lines = String(text ?? "").split(/\r?\n/);
  const statusLine = (lines[0] || "").trim();
  const headers = {};
  for (let i = 1; i < lines.length; i += 1) {
    const line = lines[i];
    if (!line) continue;
    const colon = line.indexOf(":");
    if (colon <= 0) continue;
    const key = line.slice(0, colon).trim().toLowerCase();
    const value = line.slice(colon + 1).trim();
    headers[key] = value;
  }
  return { statusLine, headers };
}

function parseSsdpResponse(message, rinfo = {}) {
  const text = Buffer.isBuffer(message)
    ? message.toString("utf8")
    : String(message ?? "");
  if (!text.trim()) return null;

  const { statusLine, headers } = parseSsdpHeaders(text);
  if (!/^HTTP\/1\.[01]\s+200\b/i.test(statusLine)) {
    return null;
  }

  const lower = text.toLowerCase();
  const isHarmony =
    lower.includes("myharmony") ||
    lower.includes("harmony") ||
    lower.includes(":8088");
  if (!isHarmony) {
    return null;
  }

  let rawHost = String(rinfo?.address ?? "").trim();
  if (!rawHost && headers.location) {
    try {
      rawHost = new URL(headers.location).hostname;
    } catch {
      rawHost = "";
    }
  }
  let host = "";
  try {
    host = normalizeHost(rawHost);
  } catch {
    return null;
  }
  if (!host) return null;

  return {
    name: `Hub (${host})`,
    host,
    webUiPort: 8080,
    hbusPort: 8088,
    location: headers.location || "",
    st: headers.st || "",
    usn: headers.usn || "",
  };
}

function probeHub({
  host,
  port = 8080,
  authHeader = null,
  timeoutMs = 2000,
  requestImpl = http.request,
} = {}) {
  return new Promise((resolve) => {
    let cleanHost;
    let cleanPort;
    try {
      cleanHost = normalizeHost(host);
      cleanPort = normalizePort(port);
    } catch {
      resolve(null);
      return;
    }
    if (!cleanHost) {
      resolve(null);
      return;
    }

    let settled = false;
    const finish = (value) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(value);
    };

    const headers = { Accept: "application/json" };
    if (authHeader && typeof authHeader === "string" && !/[\r\n\u0000]/.test(authHeader)) {
      headers.Authorization = authHeader;
    }

    const req = requestImpl(
      {
        host: cleanHost,
        port: cleanPort,
        path: "/api/system-status",
        method: "GET",
        headers,
      },
      (res) => {
        const status = res.statusCode || 0;
        if (status !== 200 && status !== 401) {
          res.resume();
          finish(null);
          return;
        }
        const chunks = [];
        let bytes = 0;
        res.on("data", (chunk) => {
          bytes += chunk.length;
          if (bytes <= 65536) chunks.push(chunk);
        });
        res.on("end", () => {
          if (status === 401) {
            finish({
              name: `Hub (${cleanHost})`,
              host: cleanHost,
              port: cleanPort,
              webUiPort: cleanPort,
              hbusPort: 8088,
              firmware: "",
              authRequired: true,
              isSimulated: false,
            });
            return;
          }
          const raw = Buffer.concat(chunks).toString("utf8");
          let parsed = null;
          try {
            parsed = JSON.parse(raw);
          } catch {
            parsed = null;
          }
          const firmware =
            parsed && typeof parsed.firmware === "string" ? parsed.firmware.trim() : "";
          const uname =
            parsed && typeof parsed.uname === "string" ? parsed.uname : "";
          const isSimulated =
            uname.toLowerCase().includes("sim") || cleanPort === 8787;
          finish({
            name: `Hub (${cleanHost})`,
            host: cleanHost,
            port: cleanPort,
            webUiPort: cleanPort,
            hbusPort: 8088,
            firmware,
            authRequired: false,
            isSimulated,
          });
        });
        res.on("error", () => finish(null));
      }
    );

    const timer = setTimeout(() => {
      req.destroy();
      finish(null);
    }, timeoutMs);

    req.on("error", () => finish(null));
    req.end();
  });
}

async function fetchHubId({
  host,
  hbusPort = 8088,
  timeoutMs = 2000,
  requestImpl = http.request,
} = {}) {
  return new Promise((resolve) => {
    let cleanHost;
    try {
      cleanHost = normalizeHost(host);
    } catch {
      resolve("");
      return;
    }
    if (!cleanHost) {
      resolve("");
      return;
    }
    const body = JSON.stringify({ id: 1, cmd: "setup.account?getProvisionInfo", params: {} });
    let settled = false;
    const finish = (value) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(value);
    };
    let req;
    try {
      req = requestImpl(
        {
          host: cleanHost,
          port: hbusPort,
          path: "/",
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "Content-Length": Buffer.byteLength(body),
            Origin: "http://sl.dhg.myharmony.com",
          },
        },
        (res) => {
          const chunks = [];
          let bytes = 0;
          res.on("data", (chunk) => {
            bytes += chunk.length;
            if (bytes <= 65536) chunks.push(chunk);
          });
          res.on("end", () => {
            try {
              const parsed = JSON.parse(Buffer.concat(chunks).toString("utf8"));
              const id = parsed?.data?.activeRemoteId;
              const value = id === null || id === undefined ? "" : String(id).trim();
              finish(value && value !== "null" ? value : "");
            } catch {
              finish("");
            }
          });
          res.on("error", () => finish(""));
        }
      );
    } catch {
      finish("");
      return;
    }
    const timer = setTimeout(() => {
      req.destroy();
      finish("");
    }, timeoutMs);
    req.on("error", () => finish(""));
    req.end(body);
  });
}

function scanSsdp({
  timeoutMs = 1500,
  createSocket = () => dgram.createSocket("udp4"),
} = {}) {
  return new Promise((resolve) => {
    const discovered = new Map();
    let socket;
    try {
      socket = createSocket();
    } catch {
      resolve([]);
      return;
    }

    let closed = false;
    const closeSocket = () => {
      if (closed) return;
      closed = true;
      clearTimeout(timer);
      try {
        socket.close();
      } catch {}
      resolve([...discovered.values()]);
    };

    const timer = setTimeout(closeSocket, timeoutMs);

    socket.on("error", () => {
      closeSocket();
    });

    socket.on("message", (msg, rinfo) => {
      const parsed = parseSsdpResponse(msg, rinfo);
      if (parsed && !discovered.has(parsed.host)) {
        discovered.set(parsed.host, parsed);
      }
    });

    try {
      socket.bind(0, () => {
        try {
          if (typeof socket.setBroadcast === "function") {
            socket.setBroadcast(true);
          }
        } catch {}
        const buf = Buffer.from(SSDP_MSEARCH_PAYLOAD, "utf8");
        try {
          socket.send(buf, 0, buf.length, SSDP_PORT, SSDP_ADDRESS, (err) => {
            if (err) closeSocket();
          });
        } catch {
          closeSocket();
        }
      });
    } catch {
      closeSocket();
    }
  });
}

// ---------------------------------------------------------------------------
// Harmony-NG (the replacement firmware): hub_daemon answers GET /health with
// "service": "hub_daemon" on port 8089 and announces _harmony-ng._tcp over
// mDNS (harmony-ng docs/API.md 1.1 and 1.11). Its own web console on that
// port is what the desktop app shows for such a hub (docs/HARMONY_NG.md).

const HARMONY_NG_PORT = 8089;
const MDNS_ADDRESS = "224.0.0.251";
const MDNS_PORT = 5353;
const HARMONY_NG_SERVICE = "_harmony-ng._tcp.local";

function getJson({ host, port, path, timeoutMs, requestImpl, headers = {} }) {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (value) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(value);
    };
    let req;
    try {
      req = requestImpl(
        { host, port, path, method: "GET", headers: { Accept: "application/json", ...headers } },
        (res) => {
          const chunks = [];
          let bytes = 0;
          res.on("data", (chunk) => {
            bytes += chunk.length;
            if (bytes <= 65536) chunks.push(chunk);
          });
          res.on("end", () => {
            if ((res.statusCode || 0) !== 200) return finish(null);
            try {
              finish(JSON.parse(Buffer.concat(chunks).toString("utf8")));
            } catch {
              finish(null);
            }
          });
          res.on("error", () => finish(null));
        }
      );
    } catch {
      finish(null);
      return;
    }
    const timer = setTimeout(() => {
      req.destroy();
      finish(null);
    }, timeoutMs);
    req.on("error", () => finish(null));
    req.end();
  });
}

/** A Harmony-NG hub at host:port, or null. /health needs no credentials. */
async function probeHarmonyNg({
  host,
  port = HARMONY_NG_PORT,
  authHeader = null,
  timeoutMs = 2000,
  requestImpl = http.request,
} = {}) {
  let cleanHost;
  let cleanPort;
  try {
    cleanHost = normalizeHost(host);
    cleanPort = normalizePort(port);
  } catch {
    return null;
  }
  if (!cleanHost) return null;
  const health = await getJson({ host: cleanHost, port: cleanPort, path: "/health", timeoutMs, requestImpl });
  if (!health || health.service !== "hub_daemon") return null;
  const headers =
    authHeader && typeof authHeader === "string" && !/[\r\n\u0000]/.test(authHeader)
      ? { Authorization: authHeader }
      : {};
  const status =
    (await getJson({ host: cleanHost, port: cleanPort, path: "/api/status", timeoutMs, requestImpl, headers })) || {};
  const version = typeof status.version === "string" ? status.version : String(health.version || "");
  const hubName = typeof status.hub_name === "string" ? status.hub_name.trim() : "";
  const hubId = typeof status.hub_id === "string" && status.hub_id !== "unknown" ? status.hub_id : "";
  return {
    name: hubName || `Harmony-NG hub (${cleanHost})`,
    host: cleanHost,
    port: cleanPort,
    webUiPort: cleanPort,
    hbusPort: 8088,
    firmware: `Harmony-NG ${version}`.trim(),
    kind: "harmony-ng",
    ...(hubId ? { hubId } : {}),
    authRequired: false,
    isSimulated: false,
  };
}

/** A Melodious hub at host:port, else a Harmony-NG hub there (or on 8089). */
async function probeAnyHub({ host, port = 8080, kind = "", authHeader = null, timeoutMs = 2000, requestImpl = http.request } = {}) {
  // Harmony-NG's port, or a hub known to run it: ask Harmony-NG first. A hub
  // with sign-in on answers 401 to Melodious' probe route too.
  if (kind === "harmony-ng" || Number(port) === HARMONY_NG_PORT) {
    const ng = await probeHarmonyNg({ host, port, authHeader, timeoutMs, requestImpl });
    if (ng) return ng;
  }
  if (kind !== "harmony-ng") {
    const melodious = await probeHub({ host, port, authHeader, timeoutMs, requestImpl });
    if (melodious) return melodious;
  }
  const ports = [port, HARMONY_NG_PORT].filter((p, i, all) => p !== 8080 && p !== 8787 && all.indexOf(p) === i);
  for (const p of ports) {
    const ng = await probeHarmonyNg({ host, port: p, authHeader, timeoutMs, requestImpl });
    if (ng) return ng;
  }
  return null;
}

function encodeDnsName(name) {
  const parts = [];
  for (const label of String(name).replace(/\.$/, "").split(".")) {
    const bytes = Buffer.from(label, "utf8");
    parts.push(Buffer.from([bytes.length]), bytes);
  }
  parts.push(Buffer.from([0]));
  return Buffer.concat(parts);
}

/** One PTR question for [service], asking for a unicast answer (QU bit). */
function buildMdnsQuery(service = HARMONY_NG_SERVICE) {
  return Buffer.concat([
    Buffer.from([0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0]),
    encodeDnsName(service),
    Buffer.from([0, 12, 0x80, 1]),
  ]);
}

function readDnsName(buf, start) {
  const labels = [];
  let pos = start;
  let end = -1;
  for (let jumps = 0; jumps < 32; ) {
    const len = buf[pos];
    if (len === undefined) throw new RangeError("name past the end");
    if (len === 0) {
      if (end < 0) end = pos + 1;
      break;
    }
    if ((len & 0xc0) === 0xc0) {
      if (end < 0) end = pos + 2;
      pos = ((len & 0x3f) << 8) | buf[pos + 1];
      jumps += 1;
      continue;
    }
    labels.push(buf.toString("utf8", pos + 1, pos + 1 + len));
    pos += len + 1;
  }
  return { name: labels.join("."), end };
}

/** The Harmony-NG hubs announced in one mDNS response. */
function parseMdnsResponse(buf, sender = "") {
  try {
    if (!Buffer.isBuffer(buf) || buf.length < 12) return [];
    const qd = buf.readUInt16BE(4);
    const count = buf.readUInt16BE(6) + buf.readUInt16BE(8) + buf.readUInt16BE(10);
    let pos = 12;
    for (let i = 0; i < qd; i += 1) pos = readDnsName(buf, pos).end + 4;
    const srv = new Map();
    const txt = new Map();
    const a = new Map();
    for (let i = 0; i < count; i += 1) {
      const { name, end } = readDnsName(buf, pos);
      const type = buf.readUInt16BE(end);
      const len = buf.readUInt16BE(end + 8);
      const rdata = end + 10;
      const key = name.toLowerCase();
      if (type === 33) {
        srv.set(key, { port: buf.readUInt16BE(rdata + 4), target: readDnsName(buf, rdata + 6).name.toLowerCase() });
      } else if (type === 16) {
        const map = {};
        for (let p = rdata; p < rdata + len; ) {
          const l = buf[p];
          const entry = buf.toString("utf8", p + 1, p + 1 + l);
          const eq = entry.indexOf("=");
          if (eq > 0) map[entry.slice(0, eq)] = entry.slice(eq + 1);
          p += l + 1;
        }
        txt.set(key, map);
      } else if (type === 1 && len === 4) {
        a.set(key, [0, 1, 2, 3].map((k) => buf[rdata + k]).join("."));
      }
      pos = rdata + len;
    }
    const out = [];
    for (const [instance, rec] of srv) {
      if (!instance.endsWith(HARMONY_NG_SERVICE)) continue;
      const host = a.get(rec.target) || sender;
      if (!host) continue;
      const t = txt.get(instance) || {};
      out.push({
        host,
        port: rec.port,
        hubId: t.id || "",
        name: t.name || instance.slice(0, -(HARMONY_NG_SERVICE.length + 1)),
        version: t.ver || "",
        authEnabled: t.auth === "1",
      });
    }
    return out;
  } catch {
    return [];
  }
}

/** Asks the LAN for Harmony-NG hubs over mDNS for [timeoutMs]. */
function browseHarmonyNg({ timeoutMs = 1500, createSocket = () => dgram.createSocket({ type: "udp4", reuseAddr: true }) } = {}) {
  return new Promise((resolve) => {
    const found = new Map();
    let socket;
    try {
      socket = createSocket();
    } catch {
      resolve([]);
      return;
    }
    let closed = false;
    const close = () => {
      if (closed) return;
      closed = true;
      clearTimeout(timer);
      try {
        socket.close();
      } catch {}
      resolve([...found.values()]);
    };
    const timer = setTimeout(close, timeoutMs);
    socket.on("error", close);
    socket.on("message", (msg, rinfo) => {
      for (const hub of parseMdnsResponse(msg, rinfo?.address || "")) {
        found.set(hub.hubId || hub.host, hub);
      }
    });
    try {
      socket.bind(0, () => {
        const query = buildMdnsQuery();
        try {
          socket.send(query, 0, query.length, MDNS_PORT, MDNS_ADDRESS, (err) => {
            if (err) close();
          });
        } catch {
          close();
        }
      });
    } catch {
      close();
    }
  });
}

async function discoverHubs({
  timeoutMs = 1500,
  probeTimeoutMs = 2000,
  authHeader = null,
  authHeaderFor = null,
  createSocket,
  requestImpl,
  browseMdns = browseHarmonyNg,
} = {}) {
  const [candidates, ngAnnounced] = await Promise.all([
    scanSsdp({ timeoutMs, createSocket }),
    browseMdns ? browseMdns({ timeoutMs }) : Promise.resolve([]),
  ]);
  const scoped = (candidate) =>
    typeof authHeaderFor === "function" ? authHeaderFor(candidate) : authHeader;
  // A Harmony-NG hub with its Logitech protocol shim on answers SSDP too:
  // probeAnyHub finds which firmware the host runs.
  const results = await Promise.all([
    ...candidates.map((candidate) =>
      probeAnyHub({
        host: candidate.host,
        port: candidate.webUiPort || 8080,
        authHeader: scoped(candidate),
        timeoutMs: probeTimeoutMs,
        requestImpl,
      })
    ),
    ...ngAnnounced.map((hub) =>
      probeHarmonyNg({
        host: hub.host,
        port: hub.port,
        authHeader: scoped({ host: hub.host, port: hub.port, hubId: hub.hubId }),
        timeoutMs: probeTimeoutMs,
        requestImpl,
      })
    ),
  ]);
  const byHost = new Map();
  for (const hub of results.filter(Boolean)) {
    const seen = byHost.get(hub.host);
    if (!seen || (hub.kind === "harmony-ng" && seen.kind !== "harmony-ng")) byHost.set(hub.host, hub);
  }
  return [...byHost.values()];
}

module.exports = {
  SSDP_ADDRESS,
  SSDP_PORT,
  SSDP_ST,
  SSDP_MSEARCH_PAYLOAD,
  parseSsdpHeaders,
  parseSsdpResponse,
  probeHub,
  fetchHubId,
  scanSsdp,
  discoverHubs,
  HARMONY_NG_PORT,
  HARMONY_NG_SERVICE,
  probeHarmonyNg,
  probeAnyHub,
  buildMdnsQuery,
  parseMdnsResponse,
  browseHarmonyNg,
};
