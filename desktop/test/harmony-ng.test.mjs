import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const {
  HARMONY_NG_SERVICE,
  probeHarmonyNg,
  probeAnyHub,
  buildMdnsQuery,
  parseMdnsResponse,
  discoverHubs,
} = require("../src/discovery.js");
const { isSameHttpOrigin, isAllowedNavigationUrl } = require("../src/security.js");
const { createSchemeHandler, harmonyNgRedirectPage } = require("../src/scheme.js");
const { createSettingsStore } = require("../src/settings.js");

/** A loopback server that answers like Harmony-NG's hub_daemon (or like nothing at all). */
function fakeHub(routes) {
  return new Promise((resolve) => {
    const server = http.createServer((req, res) => {
      const body = routes[req.url.split("?")[0]];
      if (body === undefined) {
        res.writeHead(404).end();
        return;
      }
      res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(body));
    });
    server.listen(0, "127.0.0.1", () => resolve(server));
  });
}

const NG_ROUTES = {
  "/health": { status: "ok", service: "hub_daemon", version: "4.0.0" },
  "/api/status": { ok: true, hub_name: "Living Room Hub", hub_id: "20140101-1", version: "4.0.0" },
};

test("probeHarmonyNg recognises hub_daemon and reads its name and id", async () => {
  const server = await fakeHub(NG_ROUTES);
  try {
    const hub = await probeHarmonyNg({ host: "127.0.0.1", port: server.address().port });
    assert.equal(hub.kind, "harmony-ng");
    assert.equal(hub.name, "Living Room Hub");
    assert.equal(hub.hubId, "20140101-1");
    assert.equal(hub.firmware, "Harmony-NG 4.0.0");
  } finally {
    server.close();
  }
});

test("probeHarmonyNg ignores other services", async () => {
  const server = await fakeHub({ "/health": { status: "ok", service: "something-else" } });
  try {
    assert.equal(await probeHarmonyNg({ host: "127.0.0.1", port: server.address().port }), null);
  } finally {
    server.close();
  }
});

test("probeAnyHub falls back to Harmony-NG when no Melodious hub answers", async () => {
  const server = await fakeHub(NG_ROUTES);
  try {
    const port = server.address().port;
    const hub = await probeAnyHub({ host: "127.0.0.1", port });
    assert.equal(hub.kind, "harmony-ng");
    assert.equal(hub.port, port);
  } finally {
    server.close();
  }
});

function dnsName(name) {
  const parts = [];
  for (const label of name.split(".")) parts.push(Buffer.from([label.length]), Buffer.from(label));
  parts.push(Buffer.from([0]));
  return Buffer.concat(parts);
}

function record(owner, type, rdata) {
  const head = Buffer.from([0, type, 0x80, 1, 0, 0, 0x11, 0x94, rdata.length >> 8, rdata.length & 0xff]);
  return Buffer.concat([dnsName(owner), head, rdata]);
}

test("parseMdnsResponse reads a hub's SRV, TXT and A records", () => {
  const instance = `Living-Room-Hub.${HARMONY_NG_SERVICE}`;
  const target = "harmony-ng-abc.local";
  const txt = Buffer.concat(
    ["id=20140101-1", "ver=4.0.0", "api=2", "auth=1", "name=Living Room Hub"].map((kv) =>
      Buffer.concat([Buffer.from([kv.length]), Buffer.from(kv)])
    )
  );
  const packet = Buffer.concat([
    Buffer.from([0, 0, 0x84, 0, 0, 0, 0, 4, 0, 0, 0, 0]),
    record(HARMONY_NG_SERVICE, 12, dnsName(instance)),
    record(instance, 33, Buffer.concat([Buffer.from([0, 0, 0, 0, 0x1f, 0x99]), dnsName(target)])),
    record(instance, 16, txt),
    record(target, 1, Buffer.from([192, 168, 1, 50])),
  ]);
  assert.deepEqual(parseMdnsResponse(packet, "192.168.1.99"), [
    { host: "192.168.1.50", port: 8089, hubId: "20140101-1", name: "Living Room Hub", version: "4.0.0", authEnabled: true },
  ]);
  assert.deepEqual(parseMdnsResponse(Buffer.from([1, 2, 3])), []);
  const query = buildMdnsQuery();
  assert.equal(query[5], 1);
  assert.equal(query[query.length - 3], 12);
});

test("discoverHubs lists hubs announced over mDNS", async () => {
  const server = await fakeHub(NG_ROUTES);
  try {
    const port = server.address().port;
    const found = await discoverHubs({
      timeoutMs: 50,
      createSocket: () => {
        throw new Error("no SSDP in this test");
      },
      browseMdns: async () => [{ host: "127.0.0.1", port, hubId: "20140101-1", name: "x", version: "4.0.0" }],
    });
    assert.equal(found.length, 1);
    assert.equal(found[0].kind, "harmony-ng");
  } finally {
    server.close();
  }
});

test("only the active Harmony-NG console is allowed besides the app", () => {
  const origin = "http://192.168.1.50:8089";
  assert.equal(isSameHttpOrigin("http://192.168.1.50:8089/#/activities", origin), true);
  assert.equal(isSameHttpOrigin("http://192.168.1.51:8089/", origin), false);
  assert.equal(isSameHttpOrigin("http://192.168.1.50:8080/", origin), false);
  assert.equal(isSameHttpOrigin("http://user:pw@192.168.1.50:8089/", origin), false);
  assert.equal(isSameHttpOrigin("http://192.168.1.50:8089/", null), false);
  assert.equal(isAllowedNavigationUrl("http://192.168.1.50:8089/"), false);
});

test("the shell page hands a Harmony-NG hub over to its console", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "melodious-ng-shell-"));
  fs.writeFileSync(path.join(dir, "index.html"), "<!doctype html><html><head><script>window.X=1;</script></head><body>shell</body></html>");
  for (const name of ["harmony-shell.js", "harmony-shell.css", "activity-ui.js", "activity-ui.css"]) {
    fs.writeFileSync(path.join(dir, name), "");
  }
  try {
    let consoleUrl = "http://192.168.1.50:8089/";
    const handler = createSchemeHandler({
      shellDir: dir,
      getHub: () => null,
      getPageMode: () => "shell",
      getHarmonyNgConsoleUrl: () => consoleUrl,
    });
    const res = await handler.handle(new Request("melodious://app/"));
    const html = await res.text();
    assert.match(html, /http-equiv="refresh" content="0;url=http:\/\/192\.168\.1\.50:8089\/"/);
    assert.equal(res.headers.get("Content-Security-Policy"), "default-src 'none'");
    consoleUrl = null;
    assert.match(await (await handler.handle(new Request("melodious://app/"))).text(), /shell/);
    assert.doesNotMatch(harmonyNgRedirectPage('http://x/"><script>'), /<script>/);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("a hub's kind is remembered, and only a probe changes it", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "melodious-ng-settings-"));
  try {
    const store = createSettingsStore({ dir, env: {} });
    store.setHub({ host: "192.168.1.50", port: 8089, hubId: "20140101-1", kind: "harmony-ng" });
    assert.equal(store.getActiveHub().kind, "harmony-ng");
    store.setHub({ host: "192.168.1.50", port: 8089, hubId: "20140101-1", name: "Den" });
    assert.equal(store.getActiveHub().kind, "harmony-ng");
    const again = createSettingsStore({ dir, env: {} });
    assert.equal(again.listHubs()[0].kind, "harmony-ng");
    again.setHub({ host: "192.168.1.50", port: 8080, hubId: "20140101-1", kind: "" });
    assert.equal(again.getActiveHub().kind, undefined);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("a real hub_daemon (HARMONY_NG_TEST_HOST)", { skip: !process.env.HARMONY_NG_TEST_HOST }, async () => {
  const [host, port] = process.env.HARMONY_NG_TEST_HOST.split(":");
  const hub = await probeAnyHub({ host, port: Number(port || 8089) });
  assert.equal(hub.kind, "harmony-ng");
  assert.match(hub.firmware, /^Harmony-NG /);
});
