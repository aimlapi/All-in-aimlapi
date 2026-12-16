package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies WorkBuddy (CN) and WorkBuddy AI (Global) image generation, multipart/JSON editing,
 * /v3/config media discovery, policy isolation, OAuth 401 refresh, failover, privacy and exposure.
 */
public final class WorkBuddyImagesGatewayHttpTest {
    private static final String AUTH = "fixture-auth";

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }

    private static VendorPolicyGatewayHttpTest.Result send(
            NanoHTTPD gateway, String path, String verb, byte[] body, String contentType, boolean admin)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + gateway.getListeningPort() + path).openConnection();
        conn.setRequestMethod(verb);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("Authorization", "Bearer " + AUTH);
        if (admin) {
            conn.setRequestProperty("X-All-In-Management", GatewayManagementCredential.get());
        }
        try {
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", contentType);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body);
                }
            }
            VendorPolicyGatewayHttpTest.Result result = new VendorPolicyGatewayHttpTest.Result();
            result.status = conn.getResponseCode();
            try (InputStream in = result.status >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                result.body = in == null ? "" : readUtf8(in);
            }
            return result;
        } finally {
            conn.disconnect();
        }
    }

    private static String readUtf8(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[2048];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8.name());
    }

    private static void testPolicyAndCatalog() throws Exception {
        JSONObject apiAccount = new JSONObject().put("id", "wb-key").put("type", "api")
                .put("access", "ck_synthetic_abcdef12");
        JSONObject oauthAccount = new JSONObject().put("id", "wb-oauth").put("type", "oauth")
                .put("access", "oa-access").put("uid", "user-123");

        Map<String, String> cnGen = WorkBuddyPolicy.imageHeaders("workbuddy",
                "https://copilot.tencent.com/v2/images/generations", "ck_synthetic_abcdef12", apiAccount);
        check("Bearer ck_synthetic_abcdef12".equals(cnGen.get("Authorization")), "CN image auth header");
        check("ck_synthetic_abcdef12".equals(cnGen.get("X-API-Key")), "CN image API key header");
        check(cnGen.get("User-Agent").contains("WorkBuddy/5.13.1"), "CN image WorkBuddy User-Agent");

        Map<String, String> aiEdit = WorkBuddyPolicy.imageHeaders("workbuddy-ai",
                "https://www.workbuddy.ai/v2/images/edits", "oa-access", oauthAccount);
        check("Bearer oa-access".equals(aiEdit.get("Authorization")), "AI image OAuth header");
        check("www.workbuddy.ai".equals(aiEdit.get("X-Domain")), "AI image default domain header");
        check(!aiEdit.containsKey("X-API-Key"), "OAuth account must not emit X-API-Key");

        check(WorkBuddyPolicy.imageHeaders("workbuddy", "https://copilot.tencent.com/v2/chat/completions",
                "ck_synthetic_abcdef12", apiAccount).isEmpty(), "imageHeaders must reject chat path");
        check(WorkBuddyPolicy.imageHeaders("workbuddy-ai", "https://copilot.tencent.com/v2/images/generations",
                "oa-access", oauthAccount).isEmpty(), "imageHeaders must reject cross-realm host");
        check(WorkBuddyPolicy.imageHeaders("workbuddy", "https://copilot.tencent.com/v2/images/generations?x=1",
                "ck_synthetic_abcdef12", apiAccount).isEmpty(), "imageHeaders must reject query strings");
        check(WorkBuddyPolicy.headers("workbuddy", "https://copilot.tencent.com/v2/images/generations",
                "ck_synthetic_abcdef12", apiAccount, null, null).isEmpty(), "chat headers() stays strict");

        JSONObject v3Data = new JSONObject()
                .put("agents", new JSONArray()
                        .put(new JSONObject().put("name", "cli").put("models", new JSONArray()
                                .put("glm-5").put("hy-image-3.5").put("kling-video-v3"))))
                .put("models", new JSONArray()
                        .put(new JSONObject().put("id", "glm-5").put("name", "GLM-5"))
                        .put(new JSONObject().put("id", "hy-image-3.5").put("name", "HY Image 3.5")
                                .put("tags", new JSONArray().put("text-to-image")))
                        .put(new JSONObject().put("id", "custom-img").put("displayName", "Custom Draw")
                                .put("tags", new JSONArray().put("image-to-image")))
                        .put(new JSONObject().put("id", "kling-video-v3")
                                .put("tags", new JSONArray().put("text-to-video"))))
                .put("modelPromotions", new JSONArray()
                        .put(new JSONObject().put("id", "hunyuan-image-alpha").put("name", "Hunyuan Alpha")
                                .put("tags", new JSONArray().put("text-to-image")))
                        .put(new JSONObject().put("id", "minimax-video-h3")
                                .put("tags", new JSONArray().put("text-to-video"))));

        List<String> imageIds = new ArrayList<>();
        JSONObject imageMeta = new JSONObject();
        Set<String> excludedMediaIds = new LinkedHashSet<>();
        UpstreamCatalog.workbuddyMedia("workbuddy-ai", v3Data,
                imageIds, imageMeta, excludedMediaIds);
        List<String> rawChat = UpstreamCatalog.workbuddy(v3Data, new JSONObject());
        List<String> chatModels = new ArrayList<>();
        for (String m : rawChat) {
            if (!excludedMediaIds.contains(m) && !WorkBuddyImages.isKnownImageModel(m)
                    && !WorkBuddyImages.isKnownVideoModel(m)) {
                chatModels.add(m);
            }
        }

        check(chatModels.size() == 1 && "glm-5".equals(chatModels.get(0)),
                "chat models must exclude image and video models: " + chatModels);
        check(imageIds.contains("hy-image-3.5") && imageIds.contains("custom-img"),
                "workbuddy-ai media discovery captures image models: " + imageIds);
        check(!imageIds.contains("hunyuan-image-alpha"),
                "CN-pinned hunyuan-image-alpha must not bind to workbuddy-ai");
        check(!imageIds.contains("kling-video-v3") && !imageIds.contains("minimax-video-h3"),
                "video models must stay out of WorkBuddy image list");
        check(excludedMediaIds.contains("kling-video-v3") && excludedMediaIds.contains("minimax-video-h3")
                        && excludedMediaIds.contains("hunyuan-image-alpha") && excludedMediaIds.contains("hy-image-3.5"),
                "image and video models must be marked as excluded from chat IDs: " + excludedMediaIds);
        check("Custom Draw".equals(imageMeta.optJSONObject("custom-img").optString("display_name")),
                "image metadata keeps upstream displayName");
    }

    private static JSONObject usageTotals() {
        UsageLedger.flushPending();
        return UsageLedger.summary(1, "model").getJSONObject("totals");
    }

    private static void checkUsage(JSONObject before, int requests, int attempts) {
        JSONObject after = usageTotals();
        check(after.optLong("requests") - before.optLong("requests") == requests,
                "wrong logical image request count: " + before + " -> " + after);
        check(after.optLong("attempts") - before.optLong("attempts") == attempts,
                "wrong image attempt count: " + before + " -> " + after);
    }

    private static void testGatewayHttp() throws Exception {
        List<String> dispatchedUrls = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger assetDownloads = new AtomicInteger();
        AtomicInteger cnAttempt = new AtomicInteger();
        AtomicInteger auth401Stage = new AtomicInteger();

        try (VendorPolicyGatewayHttpTest.Upstream upstream = new VendorPolicyGatewayHttpTest.Upstream((r, ordinal) -> {
            if ("/assets/cn.png".equals(r.path) || "/assets/edit.png".equals(r.path)) {
                assetDownloads.incrementAndGet();
                check(r.headers.get("Authorization") == null, "asset download sends no WorkBuddy token");
                return new VendorPolicyGatewayHttpTest.Reply(200, "image/png", "PNGDATA");
            }
            if ("/assets/broken.png".equals(r.path)) {
                return new VendorPolicyGatewayHttpTest.Reply(500, "text/plain", "err");
            }
            check(r.headers.get("Content-Encoding") == null,
                    "WorkBuddy upstream image body must never be gzip-compressed: " + r.headers);
            check(r.headers.get("User-Agent") != null && r.headers.get("User-Agent").equals("hy-image-3.5".equals(r.body.optString("model"))
                    ? "WorkBuddy/5.12.4 workbuddy-ai/5.12.4 CLI/2.181.0"
                    : "WorkBuddy/5.13.1 WorkBuddy/5.13.1 CLI/2.185.0"),
                    "upstream image receives WorkBuddy User-Agent");

            String model = r.body.optString("model");
            String prompt = r.body.optString("prompt");

            if ("prompt-401-refresh".equals(prompt)) {
                int step = auth401Stage.incrementAndGet();
                if (step == 1) {
                    check("Bearer oa-initial".equals(r.headers.get("Authorization")), "first call uses initial token");
                    return new VendorPolicyGatewayHttpTest.Reply(401, "application/json",
                            "{\"code\":401,\"msg\":\"expired\"}").invalidBearer();
                }
                check("Bearer oa-refreshed".equals(r.headers.get("Authorization")), "retry uses refreshed token");
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json",
                        "{\"code\":0,\"data\":{\"created\":10,\"data\":[{\"url\":\"https://cos.ap-guangzhou.myqcloud.com/refreshed.png\"}]}}");
            }

            if ("prompt-failover-429".equals(prompt)) {
                int step = cnAttempt.incrementAndGet();
                if (step == 1) {
                    return new VendorPolicyGatewayHttpTest.Reply(429, "application/json",
                            "{\"code\":429,\"msg\":\"rate limited\"}");
                }
                check("Bearer ck_cn_backup_123456".equals(r.headers.get("Authorization")),
                        "429 fails over to second CN account");
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json",
                        "{\"code\":0,\"data\":{\"created\":11,\"data\":[{\"url\":\"https://cos.ap-guangzhou.myqcloud.com/backup.png\"}]}}");
            }

            if ("prompt-opaque-401".equals(prompt)) {
                return new VendorPolicyGatewayHttpTest.Reply(401, "application/json", "{}");
            }
            if ("prompt-incomplete-429".equals(prompt)) {
                return new VendorPolicyGatewayHttpTest.Reply(429, "application/json",
                        "{\"code\":429,\"msg\":\"rate limited\"}").truncated(20);
            }
            if ("prompt-explicit-429".equals(prompt)) {
                return new VendorPolicyGatewayHttpTest.Reply(429, "application/json",
                        "{\"code\":429,\"msg\":\"rate limited\"}");
            }
            if ("prompt-400-failfast".equals(prompt)) {
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"code\":14401,\"msg\":\"model discontinued\"}");
            }

            if ("/v2/images/edits".equals(r.path)) {
                check("hunyuan-image-alpha-edit".equals(model), "edit upstream receives bare model: " + model);
                JSONArray imgs = r.body.optJSONArray("image");
                check(imgs != null && imgs.length() == 1, "edit sends image array: " + r.body);
                if ("multipart-edit".equals(prompt)) {
                    check(imgs.getString(0).startsWith("data:image/jpeg;base64,"),
                            "multipart image becomes data URL: " + imgs);
                    check(r.body.optString("mask").startsWith("data:image/png;base64,"),
                            "multipart mask becomes data URL");
                } else {
                    check("https://example.com/in.png".equals(imgs.getString(0)), "JSON edit image URL preserved");
                }
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json",
                        "{\"code\":0,\"data\":{\"created\":22,\"data\":[{\"url\":\"https://cdn.workbuddy.cn/edited.png\"}],\"usage\":{\"total_tokens\":2}}}");
            }

            check("/v2/images/generations".equals(r.path), "generations upstream path: " + r.path);
            check(!r.body.has("response_format"), "response_format stripped before upstream");

            if ("hy-image-3.5".equals(model)) {
                check(r.headers.get("User-Agent").contains("workbuddy-ai"), "AI route sets workbuddy-ai UA");
                check("ck_ai_key_12345678".equals(r.headers.get("X-API-Key")), "AI route sets X-API-Key");
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json",
                        "{\"code\":0,\"data\":{\"created\":33,\"data\":[{\"url\":\"https://cdn.workbuddy.ai/ai.png\"}]}}");
            }

            if ("prompt-invalid-success".equals(prompt))
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", "{\"code\":0,\"data\":{}}" );
            if ("prompt-broken-b64".equals(prompt)) {
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json",
                        "{\"code\":0,\"data\":{\"created\":34,\"data\":[{\"url\":\"http://127.0.0.1:1/assets/broken.png\"}]}}");
            }

            if ("prompt-b64".equals(prompt)) {
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json",
                        "{\"code\":0,\"data\":{\"created\":35,\"data\":[{\"url\":\"https://cos.ap-guangzhou.myqcloud.com/assets/cn.png\"}],\"usage\":{\"total_tokens\":3}}}");
            }

            if (prompt.contains("{{MASK_")) {
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json",
                        "{\"code\":0,\"data\":{\"created\":36,\"data\":[{\"url\":\"https://cos.ap-guangzhou.myqcloud.com/ok?p="
                                + prompt + "\"}]}}");
            }

            return new VendorPolicyGatewayHttpTest.Reply(200, "application/json",
                    "{\"code\":0,\"data\":{\"created\":37,\"data\":[{\"url\":\"https://cos.ap-guangzhou.myqcloud.com/cn.png\"}],\"usage\":{\"total_tokens\":1}}}");
        })) {
            long future = System.currentTimeMillis() + 3_600_000L;
            JSONObject wbOAuth = new JSONObject().put("id", "cn-oauth").put("type", "oauth")
                    .put("access", "oa-initial").put("refresh", "oa-refresh").put("expires", future)
                    .put("uid", "uid-cn");
            JSONObject wbBackup = new JSONObject().put("id", "cn-backup").put("type", "api")
                    .put("access", "ck_cn_backup_123456");
            JSONObject wbProvider = VendorPolicyGatewayHttpTest.provider("workbuddy", "openai",
                    "https://copilot.tencent.com/v2", "glm-5")
                    .put("models", new JSONArray().put("glm-5").put("hunyuan-image-alpha").put("kling-video-v3"))
                    .put("accounts", new JSONArray().put(wbOAuth).put(wbBackup));

            JSONObject aiKey = new JSONObject().put("id", "ai-key").put("type", "api")
                    .put("access", "ck_ai_key_12345678");
            JSONObject aiProvider = VendorPolicyGatewayHttpTest.provider("workbuddy-ai", "openai",
                    "https://www.workbuddy.ai/v2", "gpt-5.4")
                    .put("models", new JSONArray().put("gpt-5.4"))
                    .put("accounts", new JSONArray().put(aiKey));

            JSONObject config = VendorPolicyGatewayHttpTest.config(wbProvider)
                    .put("privacy", new JSONObject().put("enabled", true).put("maskEmails", true))
                    .put("setup", new JSONObject().put("done", true));
            config.getJSONArray("providers").put(aiProvider);

            try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(config, upstream, false)) {
                gateway.gateway.setVendorConnectionsForTests(url -> {
                    dispatchedUrls.add(url);
                    return NetworkPolicy.openHttp("http://127.0.0.1:" + upstream.server.getLocalPort() + new URL(url).getFile());
                });
                gateway.gateway.setTokenRefreshForTests((snapshot, force) -> new JSONObject(snapshot.toString())
                        .put("access", "oa-refreshed").put("expires", System.currentTimeMillis() + 3_600_000L));

                // 1. Discovery: /v1/models, /api/config, GatewayAccessCatalog
                String modelsRaw = send(gateway, "/v1/models", "GET", null, null, false).body;
                JSONArray modelsData = new JSONObject(modelsRaw).getJSONArray("data");
                int alphaCount = 0;
                boolean hasEdit = false, hasAi = false;
                for (int i = 0; i < modelsData.length(); i++) {
                    JSONObject item = modelsData.getJSONObject(i);
                    String id = item.optString("id");
                    if ("workbuddy/hunyuan-image-alpha".equals(id)) {
                        alphaCount++;
                        check("image".equals(item.optString("media_type")), "CN image media_type");
                    }
                    if ("workbuddy/hunyuan-image-alpha-edit".equals(id)) hasEdit = true;
                    if ("workbuddy-ai/hy-image-3.5".equals(id)) hasAi = true;
                }
                check(alphaCount == 1 && hasEdit && hasAi,
                        "expected deduplicated CN + AI image models in /v1/models: " + modelsRaw);

                JSONObject cfgView = new JSONObject(send(gateway, "/api/config", "GET", null, null, true).body);
                check(cfgView.getJSONArray("workBuddyImageModels").length() == 3,
                        "config exposes 3 WorkBuddy image models: " + cfgView.opt("workBuddyImageModels"));
                check(GatewayAccessCatalog.build(config, System.currentTimeMillis(), null).toString()
                        .contains("workbuddy-ai/hy-image-3.5"), "access catalog lists workbuddy-ai image model");
                check(upstream.requests.isEmpty(), "catalog queries hit zero upstream requests");

                // 2. CN & AI generations (prefixed & bare)
                JSONObject beforeSingle = usageTotals();
                VendorPolicyGatewayHttpTest.Result cnRes = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/generations", new JSONObject()
                                .put("model", "workbuddy/hunyuan-image-alpha")
                                .put("prompt", "A red lantern for alice@example.com"));
                check(cnRes.status == 200 && cnRes.body.contains("alice@example.com"),
                        "CN image unwraps and restores privacy tokens: " + cnRes.status + " " + cnRes.body);
                checkUsage(beforeSingle, 1, 1);
                check(dispatchedUrls.contains("https://copilot.tencent.com/v2/images/generations"),
                        "CN route hits copilot.tencent.com");
                check(!upstream.requests.get(upstream.requests.size() - 1).body.optString("prompt")
                        .contains("alice@example.com"), "upstream never saw raw email");

                VendorPolicyGatewayHttpTest.Result aiRes = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/generations", new JSONObject()
                                .put("model", "hy-image-3.5")
                                .put("prompt", "Blue skyline"));
                check(aiRes.status == 200 && aiRes.body.contains("cdn.workbuddy.ai/ai.png"),
                        "bare hy-image-3.5 resolves to workbuddy-ai: " + aiRes.status + " " + aiRes.body);
                check(dispatchedUrls.contains("https://www.workbuddy.ai/v2/images/generations"),
                        "AI route hits www.workbuddy.ai");

                // 3. b64_json hydration & safe URL fallback
                VendorPolicyGatewayHttpTest.Result b64Res = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/generations", new JSONObject()
                                .put("model", "workbuddy/hunyuan-image-alpha")
                                .put("prompt", "prompt-b64")
                                .put("response_format", "b64_json"));
                JSONObject b64Item = new JSONObject(b64Res.body).getJSONArray("data").getJSONObject(0);
                check("UE5HREFUQQ==".equals(b64Item.optString("b64_json")) && !b64Item.has("url")
                        && assetDownloads.get() == 1, "b64_json hydrated from allowlisted asset URL: " + b64Res.body);

                VendorPolicyGatewayHttpTest.Result b64Fallback = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/generations", new JSONObject()
                                .put("model", "workbuddy/hunyuan-image-alpha")
                                .put("prompt", "prompt-broken-b64")
                                .put("response_format", "b64_json"));
                check(b64Fallback.status == 200 && b64Fallback.body.contains("assets/broken.png"),
                        "failed asset download safely falls back to keeping URL: " + b64Fallback.body);

                // 4. JSON & multipart edits
                VendorPolicyGatewayHttpTest.Result jsonEdit = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/edits", new JSONObject()
                                .put("model", "workbuddy/hunyuan-image-alpha-edit")
                                .put("prompt", "add hat")
                                .put("image", "https://example.com/in.png"));
                check(jsonEdit.status == 200 && jsonEdit.body.contains("edited.png"),
                        "JSON image edit succeeds: " + jsonEdit.status + " " + jsonEdit.body);

                String form = "--wbform\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nhunyuan-image-alpha-edit\r\n"
                        + "--wbform\r\nContent-Disposition: form-data; name=\"prompt\"\r\n\r\nmultipart-edit\r\n"
                        + "--wbform\r\nContent-Disposition: form-data; name=\"image\"; filename=\"pic.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n\u00ff\u00d8\r\n"
                        + "--wbform\r\nContent-Disposition: form-data; name=\"mask\"; filename=\"mask.png\"\r\nContent-Type: image/png\r\n\r\nPNG\r\n--wbform--\r\n";
                VendorPolicyGatewayHttpTest.Result mpEdit = send(gateway, "/v1/images/edits", "POST",
                        form.getBytes(StandardCharsets.ISO_8859_1), "multipart/form-data; boundary=wbform", false);
                check(mpEdit.status == 200 && mpEdit.body.contains("edited.png"),
                        "multipart edit succeeds: " + mpEdit.status + " " + mpEdit.body);
                check(dispatchedUrls.contains("https://copilot.tencent.com/v2/images/edits"),
                        "edit route hits /v2/images/edits");

                int beforeUnknown = upstream.requests.size();
                VendorPolicyGatewayHttpTest.Result unknown = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/generations", new JSONObject().put("model", "workbuddy/hunyuan-image-alpha")
                                .put("prompt", "prompt-invalid-success"));
                check(unknown.status == 502 && upstream.requests.size() == beforeUnknown + 1,
                        "unparseable successful dispatch must not create a second upstream request");

                for (String prompt : new String[]{"prompt-opaque-401", "prompt-incomplete-429"}) {
                    int before = upstream.requests.size();
                    JSONObject ledger = usageTotals();
                    VendorPolicyGatewayHttpTest.Result refused = VendorPolicyGatewayHttpTest.post(gateway,
                            "/v1/images/generations", new JSONObject().put("model", "workbuddy/hunyuan-image-alpha")
                                    .put("prompt", prompt));
                    check(refused.status == (prompt.endsWith("401") ? 401 : 429)
                                    && upstream.requests.size() == before + 1,
                            "uncertain image response is processed with exactly one upstream send: " + prompt);
                    checkUsage(ledger, 1, 1);
                }

                // 5. OAuth 401 refresh, 429 failover & 400 fail-fast
                VendorPolicyGatewayHttpTest.Result refreshed = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/generations", new JSONObject()
                                .put("model", "workbuddy/hunyuan-image-alpha")
                                .put("prompt", "prompt-401-refresh"));
                check(refreshed.status == 200 && auth401Stage.get() == 2 && refreshed.body.contains("refreshed.png"),
                        "OAuth 401 triggers single token refresh and retry: " + refreshed.status + " " + refreshed.body);

                JSONObject beforeSwitch = usageTotals();
                VendorPolicyGatewayHttpTest.Result failover = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/generations", new JSONObject()
                                .put("model", "workbuddy/hunyuan-image-alpha")
                                .put("prompt", "prompt-failover-429"));
                check(failover.status == 200 && cnAttempt.get() == 2 && failover.body.contains("backup.png"),
                        "429 fails over to second CN account: " + failover.status + " " + failover.body);

                checkUsage(beforeSwitch, 1, 2);
                JSONArray recent = new JSONObject(send(gateway, "/api/sessions?limit=8&provider=workbuddy",
                        "GET", null, null, true).body).getJSONArray("sessions");
                JSONObject completed = recent.getJSONObject(0);
                JSONObject refused = recent.getJSONObject(1);
                check(!completed.optString("requestId").isEmpty()
                                && completed.optString("requestId").equals(refused.optString("requestId"))
                                && completed.optInt("attempt") == 2 && refused.optInt("attempt") == 1
                                && "cn-backup".equals(completed.optString("accountId"))
                                && "cn-oauth".equals(refused.optString("accountId")),
                        "image retry rows share one request and retain each actual account");

                int beforeCooled = upstream.requests.size();
                VendorPolicyGatewayHttpTest.Result cooled = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/generations", new JSONObject().put("model", "workbuddy/hunyuan-image-alpha")
                                .put("prompt", "prompt-failover-429"));
                check(cooled.status == 200 && upstream.requests.size() == beforeCooled + 1 && cnAttempt.get() == 3,
                        "subsequent request skips the cooling account and sends exactly once");

                int before400 = upstream.requests.size();
                VendorPolicyGatewayHttpTest.Result failFast400 = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/generations", new JSONObject()
                                .put("model", "workbuddy/hunyuan-image-alpha")
                                .put("prompt", "prompt-400-failfast"));
                check(failFast400.status == 400 && upstream.requests.size() == before400 + 1,
                        "400 fails fast without account rotation: " + failFast400.status);

                // 6. Local validation, chat guard, and exposure allowlist
                int beforeRejects = upstream.requests.size();
                check(VendorPolicyGatewayHttpTest.post(gateway, "/v1/chat/completions",
                        VendorPolicyGatewayHttpTest.body("workbuddy/hunyuan-image-alpha", false)).status == 400,
                        "chat endpoint refuses WorkBuddy image model locally");
                check(VendorPolicyGatewayHttpTest.post(gateway, "/v1/images/generations", new JSONObject()
                        .put("model", "workbuddy/gpt-image-2.5-sunburst").put("prompt", "test")).status == 400,
                        "discontinued model rejected locally");
                check(VendorPolicyGatewayHttpTest.post(gateway, "/v1/images/generations", new JSONObject()
                        .put("model", "workbuddy-ai/hunyuan-image-alpha").put("prompt", "test")).status == 400,
                        "cross-realm model rejected locally");
                check(VendorPolicyGatewayHttpTest.post(gateway, "/v1/images/generations", new JSONObject()
                        .put("model", "workbuddy/hunyuan-image-alpha").put("prompt", "test").put("n", 2)).status == 400,
                        "n > 1 rejected locally");

                check(VendorPolicyGatewayHttpTest.post(gateway, "/v1/images/generations", new JSONObject()
                        .put("model", "workbuddy/glm-5").put("prompt", "test")).status == 400,
                        "namespaced text model cannot enter billed image path");
                check(upstream.requests.size() == beforeRejects, "media guards send nothing upstream");

                JSONObject exposedRes = new JSONObject(send(gateway, "/api/exposed", "POST",
                        new JSONObject().put("enabled", true).put("items", new JSONArray()).toString()
                                .getBytes(StandardCharsets.UTF_8), "application/json", true).body);
                check(exposedRes.optBoolean("ok"), "exposed allowlist updated");
                String hiddenModels = send(gateway, "/v1/models", "GET", null, null, false).body;
                check(!hiddenModels.contains("hunyuan-image-alpha") && !hiddenModels.contains("hy-image-3.5"),
                        "empty exposed list hides WorkBuddy image models");
                check(VendorPolicyGatewayHttpTest.post(gateway, "/v1/images/generations", new JSONObject()
                        .put("model", "workbuddy-ai/hy-image-3.5").put("prompt", "blocked")).status == 403,
                        "unexposed model blocked with 403 before upstream");
                check(upstream.requests.size() == beforeRejects,
                        "all local rejections and exposure blocks never reached upstream");

                send(gateway, "/api/exposed", "POST",
                        new JSONObject().put("enabled", true)
                                .put("items", new JSONArray().put("workbuddy-ai/hy-image-3.5"))
                                .toString().getBytes(StandardCharsets.UTF_8), "application/json", true);
                check(send(gateway, "/v1/models", "GET", null, null, false).body.contains("workbuddy-ai/hy-image-3.5"),
                        "whitelisted workbuddy-ai model reappears in /v1/models");
                VendorPolicyGatewayHttpTest.Result allowedAi = VendorPolicyGatewayHttpTest.post(gateway,
                        "/v1/images/generations", new JSONObject()
                                .put("model", "workbuddy-ai/hy-image-3.5")
                                .put("prompt", "whitelisted ok"));
                check(allowedAi.status == 200, "whitelisted workbuddy-ai image generation succeeds");
            }

            for (boolean enabled : new boolean[]{false, true}) {
                JSONObject bounded = new JSONObject(config.toString()).put("failover",
                        new JSONObject().put("enabled", enabled).put("maxAttempts", enabled ? 1 : 8));
                try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(bounded, upstream, false)) {
                    int before = upstream.requests.size();
                    JSONObject ledger = usageTotals();
                    VendorPolicyGatewayHttpTest.Result refused = VendorPolicyGatewayHttpTest.post(gateway,
                            "/v1/images/generations", new JSONObject().put("model", "workbuddy/hunyuan-image-alpha")
                                    .put("prompt", "prompt-explicit-429"));
                    check(refused.status == 429 && upstream.requests.size() == before + 1,
                            "image failover enabled=" + enabled + " cannot exceed one send");
                    checkUsage(ledger, 1, 1);
                }
            }
        }
    }

    private static void testImageAdmissionRecheck() throws Exception {
        String model = "hunyuan-image-alpha";
        JSONObject active = new JSONObject().put("id", "picture-account").put("type", "api")
                .put("access", "ck_synthetic_image_account");
        JSONObject provider = VendorPolicyGatewayHttpTest.provider("workbuddy", "openai",
                "https://copilot.tencent.com/v2", "glm-5").put("keys", new JSONArray())
                .put("accounts", new JSONArray().put(active));
        JSONObject cfg = VendorPolicyGatewayHttpTest.config(provider).put("setup", new JSONObject().put("done", true));
        JSONObject request = new JSONObject().put("model", "workbuddy/" + model).put("prompt", "ordinary photo test");
        for (String change : new String[]{"disabled", "credential", "hidden", "catalog"}) {
            JSONObject current = new JSONObject(cfg.toString());
            JSONObject account = current.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0);
            if ("disabled".equals(change)) account.put("enabled", false);
            if ("credential".equals(change)) account.put("access", "ck_replacement_fixture");
            if ("hidden".equals(change)) current.put("exposed", new JSONObject().put("enabled", true).put("items", new JSONArray()));
            if ("catalog".equals(change)) {
                JSONObject meta = new JSONObject();
                List<String> discovered = new ArrayList<>();
                UpstreamCatalog.workbuddyMedia("workbuddy", new JSONObject().put("models", new JSONArray()
                        .put(new JSONObject().put("id", model).put("disabled", true))), discovered, meta, new LinkedHashSet<>());
                check(discovered.isEmpty() && meta.getJSONObject(model).optBoolean("disabled"), "disabled model metadata survives discovery");
                account.put("modelMeta", meta);
                check(WorkBuddyImages.catalogEntries(current, System.currentTimeMillis(), true).stream()
                        .noneMatch(entry -> ("workbuddy/" + model).equals(entry.optString("id"))), "disabled model absent from directory");
            }
            try (VendorPolicyGatewayHttpTest.Upstream upstream = new VendorPolicyGatewayHttpTest.Upstream((r, n) ->
                    new VendorPolicyGatewayHttpTest.Reply(500, "application/json", "{}"));
                 VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(cfg, upstream, false)) {
                AtomicInteger prepared = new AtomicInteger();
                gateway.gateway.setVendorConnectionsForTests(url -> {
                    prepared.incrementAndGet();
                    try {
                        ResponsesGatewayOfflineTest.set(gateway.gateway, "configJson", current);
                    } catch (Exception e) {
                        throw new java.io.IOException(e);
                    }
                    return NetworkPolicy.openHttp("http://127.0.0.1:" + upstream.server.getLocalPort() + new URL(url).getFile());
                });
                JSONObject ledger = usageTotals();
                VendorPolicyGatewayHttpTest.Result rejected = VendorPolicyGatewayHttpTest.post(gateway, "/v1/images/generations", request);
                check((rejected.status == 409 || rejected.status == 403) && prepared.get() == 1 && upstream.requests.isEmpty(),
                        "image request must stop before any send after a " + change + " change: " + rejected.status);
                checkUsage(ledger, 1, 0);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        TestPrivacyScope.initialize();
        UsageLedger.init(Files.createTempDirectory("wb-img-ledger-").toFile());
        testPolicyAndCatalog();
        PrivacyMasker.Session mask = new PrivacyMasker.Session();
        String marker = "{{MASK_TEXT_BOUND}}";
        mask.placeholderToReal.put(marker, "x".repeat(65536));
        JSONObject reply = new JSONObject().put("data", new JSONArray().put(new JSONObject()
                .put("revised_prompt", marker + marker + marker)));
        try {
            WorkBuddyImages.restoreResponseText(reply, mask);
            throw new AssertionError("placeholder expansion exceeded the response budget");
        } catch (WorkBuddyImages.Failure expected) {
            check(expected.status == 502, "bounded privacy response rejects expansion without retry");
        }
        testGatewayHttp();
        testImageAdmissionRecheck();
        System.out.println("WorkBuddy images HTTP PASS: catalog, JSON/multipart, b64, usage, admission recheck, bounded failover");
    }
}
