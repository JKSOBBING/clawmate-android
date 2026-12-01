function reply(status, body = null) {
  return new Response(body === null ? null : JSON.stringify(body), {
    status,
    headers: { "Cache-Control": "no-store", "Content-Type": "application/json; charset=utf-8" },
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname !== "/android") return reply(404);
    if (request.method !== "GET") return reply(405);
    if (!env.PGYER_API_KEY || !env.PGYER_APP_KEY || !env.ANDROID_PACKAGE_NAME) return reply(503);

    const packageName = url.searchParams.get("packageName");
    const current = url.searchParams.get("versionCode") ?? "";
    if (packageName !== env.ANDROID_PACKAGE_NAME || !/^\d{1,15}$/.test(current)) return reply(400);

    const body = new URLSearchParams({
      _api_key: env.PGYER_API_KEY,
      appKey: env.PGYER_APP_KEY,
      buildVersion: current,
    });
    if (env.PGYER_CHANNEL_KEY) body.set("channelKey", env.PGYER_CHANNEL_KEY);

    try {
      const response = await fetch("https://www.pgyer.com/apiv2/app/check", {
        method: "POST",
        body,
        redirect: "error",
        signal: AbortSignal.timeout(8000),
      });
      if (!response.ok) return reply(502);
      const { code, data } = await response.json();
      if (code !== 0 || !data || typeof data.buildHaveNewVersion !== "boolean") return reply(502);
      if (!data.buildHaveNewVersion) return reply(204);

      const versionCode = Number(data.buildVersionNo);
      const size = Number(data.buildFileSize);
      if (!Number.isSafeInteger(versionCode) || versionCode < 1 ||
          !Number.isSafeInteger(size) || size < 1 || size > 2 * 1024 ** 3) return reply(502);
      if (versionCode <= Number(current)) return reply(204);
      const download = new URL(data.downloadURL);
      if (download.origin !== "https://www.pgyer.com" || download.username || download.password ||
          !download.pathname.startsWith("/app/installUpdate/")) return reply(502);

      return reply(200, {
        packageName,
        versionCode,
        versionName: String(data.buildVersion || versionCode).slice(0, 100),
        notes: String(data.buildUpdateDescription || "").slice(0, 2000),
        downloadUrl: data.downloadURL,
        size,
      });
    } catch {
      return reply(502);
    }
  },
};
