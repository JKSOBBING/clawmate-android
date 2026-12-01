import assert from "node:assert/strict";
import test from "node:test";
import worker from "./worker.mjs";

const env = {
  PGYER_API_KEY: "server-only",
  PGYER_APP_KEY: "experience",
  ANDROID_PACKAGE_NAME: "com.clawmate.experience",
};
const request = new Request("https://updates.example.com/android?packageName=com.clawmate.experience&versionCode=12");
const data = {
  buildHaveNewVersion: true,
  buildVersionNo: "13",
  buildVersion: "beta.4",
  buildFileSize: "1234",
  downloadURL: "https://www.pgyer.com/app/installUpdate/build?sig=temporary&forceHttps=1",
  buildUpdateDescription: "修复了更新提示",
};

test("passes Android versionCode to PGYER and returns the unchanged download link", async (t) => {
  const upstream = t.mock.method(globalThis, "fetch", async () => Response.json({ code: 0, data }));
  const response = await worker.fetch(request, env);
  assert.equal(response.status, 200);
  assert.equal(response.headers.get("cache-control"), "no-store");
  assert.deepEqual(await response.json(), {
    packageName: env.ANDROID_PACKAGE_NAME,
    versionCode: 13,
    versionName: "beta.4",
    notes: "修复了更新提示",
    downloadUrl: data.downloadURL,
    size: 1234,
  });
  const [url, options] = upstream.mock.calls[0].arguments;
  assert.equal(url, "https://www.pgyer.com/apiv2/app/check");
  assert.equal(options.body.get("buildVersion"), "12");
  assert.equal(options.body.get("_api_key"), env.PGYER_API_KEY);
});

test("does not offer current versions, downgrades, or untrusted links", async (t) => {
  for (const version of ["11", "12"]) {
    t.mock.method(globalThis, "fetch", async () => Response.json({ code: 0, data: { ...data, buildVersionNo: version } }));
    assert.equal((await worker.fetch(request, env)).status, 204);
    t.mock.restoreAll();
  }
  t.mock.method(globalThis, "fetch", async () => Response.json({
    code: 0, data: { ...data, downloadURL: "http://www.pgyer.com/app/installUpdate/build" },
  }));
  assert.equal((await worker.fetch(request, env)).status, 502);
});

test("restricts callers to the configured package", async (t) => {
  const upstream = t.mock.method(globalThis, "fetch", () => { throw new Error("unexpected request"); });
  const wrongPackage = new Request("https://updates.example.com/android?packageName=com.other&versionCode=12");
  assert.equal((await worker.fetch(wrongPackage, env)).status, 400);
  assert.equal(upstream.mock.callCount(), 0);
});
