package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 覆盖 opencode-workbuddy-auth 0.2.54 关键对齐项的离线回归测试（P0 + P1 去企业云域名）：
 * 1) 刷新与登录 User-Agent: WorkBuddy/5.13.1；
 * 2) merge() 对新 refreshToken JWT exp 解码与旧 refreshExpiresAt 清理；
 * 3) 长寿命凭据 AGED_MS(24h)/AHEAD_MS(10d) 主动滚续、退避、同 token 免写盘、失败降级保活；
 * 4) 后台 TokenMaintenance 覆盖 workbuddy / workbuddy-ai（离线延迟、恢复提交、401 停试）；
 * 5) 大请求写出后断连的只读 401 探测、独立下一次请求使用新凭据与原请求防重；
 * 6) WorkBuddyFilterRefusalStream 空 tool_calls 剥离 + WorkBuddyReasoningCoalesceStream 分片合并。
 */
public final class WorkBuddyPlugin0254ParityOfflineTest {
    private static int checks;

    private static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    private static String jwt(long iatSec, long expSec) {
        String h = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8));
        JSONObject p = new JSONObject();
        if (iatSec > 0) p.put("iat", iatSec);
        if (expSec > 0) p.put("exp", expSec);
        String body = Base64.getUrlEncoder().withoutPadding().encodeToString(p.toString().getBytes(StandardCharsets.UTF_8));
        return h + "." + body + ".sig";
    }

    private static JSONObject wbProvider(String id, JSONArray accounts) {
        return new JSONObject()
                .put("id", id)
                .put("protocol", "openai")
                .put("baseUrl", WorkBuddyAuth.origin(id) + "/v2")
                .put("accounts", accounts)
                .put("keys", new JSONArray())
                .put("models", new JSONArray().put("deepseek-v4.1-flash"));
    }

    private static JSONObject oauthAccount(String id, String access, String refresh, long expires, long refreshExpiresAt) {
        JSONObject a = new JSONObject()
                .put("id", id)
                .put("name", "WB-" + id)
                .put("enabled", true)
                .put("type", "oauth")
                .put("uid", "uid-" + id)
                .put("domain", "copilot.tencent.com")
                .put("access", access)
                .put("token", access)
                .put("refresh", refresh);
        if (expires > 0) a.put("expires", expires);
        if (refreshExpiresAt > 0) a.put("refreshExpiresAt", refreshExpiresAt);
        return a;
    }

    private static JSONObject ensure(GatewayServer gw, String provider, JSONObject account) throws Exception {
        return (JSONObject) MultiAccountGatewayOfflineTest.invoke(
                gw, "ensureStoredToken",
                new Class<?>[]{String.class, JSONObject.class, String.class},
                provider, account, null);
    }

    // ------------------------------------------------------------------ 1 & 2: UA + merge() + 滑动判断

    private static void verifyRefreshHeadersAndMerge() throws Exception {
        long now = System.currentTimeMillis();
        long nowSec = now / 1000L;
        String longAccess = jwt(nowSec - 25 * 3600L, nowSec + 27 * 86400L);
        JSONObject acc = oauthAccount("a1", longAccess, "r-old", (nowSec + 27 * 86400L) * 1000L, now + 5000L);

        Map<String, String> headers = WorkBuddyAuth.refreshHeaders("copilot.tencent.com", acc);
        check("WorkBuddy/5.12.4".equals(WorkBuddyAuth.refreshHeaders("www.workbuddy.ai",acc).get("User-Agent")), "international refresh version");
        check("WorkBuddy/5.13.1".equals(headers.get("User-Agent")), "refresh must send WorkBuddy/5.13.1 UA: " + headers);
        check("r-old".equals(headers.get("X-Refresh-Token")), "refresh header carries refresh token");
        check("plugin".equals(headers.get("X-Auth-Refresh-Source")), "refresh source is plugin");

        // Case A: 新 refreshToken 为 JWT，接口未带 refreshExpiresIn -> 解新 JWT 的 exp
        long newRefreshExpSec = nowSec + 30 * 86400L;
        String newRefreshJwt = jwt(nowSec, newRefreshExpSec);
        JSONObject mergedJwt = WorkBuddyAuth.merge(acc, new JSONObject()
                .put("accessToken", jwt(nowSec, nowSec + 28 * 86400L))
                .put("refreshToken", newRefreshJwt)
                .put("expiresIn", 28 * 86400));
        check(mergedJwt.optLong("refreshExpiresAt", 0L) == newRefreshExpSec * 1000L,
                "new JWT refreshToken exp replaces stale refreshExpiresAt: " + mergedJwt.optLong("refreshExpiresAt"));

        // Case B: 新 refreshToken 非 JWT，接口未带 refreshExpiresIn -> 清除旧 refreshExpiresAt，防止误判过期
        JSONObject mergedOpaque = WorkBuddyAuth.merge(acc, new JSONObject()
                .put("accessToken", jwt(nowSec, nowSec + 28 * 86400L))
                .put("refreshToken", "opaque-new-refresh")
                .put("expiresIn", 28 * 86400));
        check(!mergedOpaque.has("refreshExpiresAt"),
                "opaque new refreshToken without expiry must drop old refreshExpiresAt");

        JSONObject mergedSame = WorkBuddyAuth.merge(acc, new JSONObject()
                .put("accessToken", longAccess).put("refreshToken", "r-old"));
        check(mergedSame.optLong("refreshExpiresAt") == acc.optLong("refreshExpiresAt"),
                "repeating the same opaque refresh token retains its known expiry");

        // Case C: 滑动续期条件判定
        check(WorkBuddyAuth.needsAheadRenewal(acc, now), "28d token aged 25h must need ahead renewal");
        String freshLong = jwt(nowSec - 3600L, nowSec + 27 * 86400L);
        JSONObject freshAcc = oauthAccount("a2", freshLong, "r2", (nowSec + 27 * 86400L) * 1000L, now + 29 * 86400_000L);
        check(!WorkBuddyAuth.needsAheadRenewal(freshAcc, now), "28d token aged 1h with 27d left does not need ahead renewal");
        String nearEndLong = jwt(nowSec - 20 * 86400L, nowSec + 8 * 86400L);
        JSONObject nearAcc = oauthAccount("a3", nearEndLong, "r3", (nowSec + 8 * 86400L) * 1000L, now + 10 * 86400_000L);
        check(WorkBuddyAuth.needsAheadRenewal(nearAcc, now), "28d token with 8d left (<=10d) must need ahead renewal");
        String shortAccess = jwt(nowSec - 30 * 60L, nowSec + 30 * 60L);
        JSONObject shortAcc = oauthAccount("a4", shortAccess, "r4", (nowSec + 30 * 60L) * 1000L, now + 86400_000L);
        check(!WorkBuddyAuth.needsAheadRenewal(shortAcc, now), "1h short token must not trigger long-lived ahead renewal");

        // Login UA check via mock ConnectionFactory
        final List<String> seenUa = new ArrayList<>();
        WorkBuddyLogin.ConnectionFactory mockFactory = url -> new HttpURLConnection(new URL(url)) {
            @Override public void connect() { }
            @Override public void disconnect() { }
            @Override public boolean usingProxy() { return false; }
            @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
            @Override public int getResponseCode() {
                seenUa.add(getRequestProperty("User-Agent"));
                return 200;
            }
            @Override public InputStream getInputStream() {
                String body = "{\"code\":0,\"data\":{\"state\":\"st1\",\"authUrl\":\"https://copilot.tencent.com/login?state=st1\"}}";
                return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
            }
        };
        WorkBuddyLogin.Flow flow = WorkBuddyLogin.begin("workbuddy",
                (p, m, path, h, b) -> WorkBuddyLogin.call(p, m, path, h, b, mockFactory));
        check("st1".equals(flow.state), "login flow started");
        check(seenUa.size() == 1 && "WorkBuddy/5.13.1".equals(seenUa.get(0)),
                "WorkBuddyLogin.call must carry User-Agent WorkBuddy/5.13.1: " + seenUa);
    }

    // ------------------------------------------------------------------ 3: 提前滚续 + 退避 + 降级保活 + 免写盘

    private static void verifyAheadRenewalFallbackAndBackoff(Path root) throws Exception {
        long now = System.currentTimeMillis();
        long nowSec = now / 1000L;
        String agedAccess = jwt(nowSec - 26 * 3600L, nowSec + 27 * 86400L);
        String freshAccess = jwt(nowSec, nowSec + 28 * 86400L);
        long agedExp = (nowSec + 27 * 86400L) * 1000L;

        // 3a. 提前滚续成功：只刷一次并落盘，随后再次调用不再刷新
        Path f1 = root.resolve("ahead-ok.json");
        JSONObject a1 = oauthAccount("wb1", agedAccess, "r-aged-1", agedExp, now + 29 * 86400_000L);
        GatewayServer gw1 = MultiAccountGatewayOfflineTest.gateway(
                MultiAccountGatewayOfflineTest.config(new JSONArray().put(wbProvider("workbuddy", new JSONArray().put(a1)))), f1);
        AtomicInteger calls1 = new AtomicInteger();
        gw1.setTokenRefreshForTests((snap, force) -> {
            calls1.incrementAndGet();
            return WorkBuddyAuth.merge(snap, new JSONObject()
                    .put("accessToken", freshAccess)
                    .put("refreshToken", "r-fresh-1")
                    .put("expiresIn", 28 * 86400));
        });
        try {
            JSONObject r1 = ensure(gw1, "workbuddy", a1);
            check(freshAccess.equals(r1.optString("access")), "aged long token rotated proactively");
            check(calls1.get() == 1, "ahead renewal executed once");
            JSONObject r2 = ensure(gw1, "workbuddy", r1);
            check(freshAccess.equals(r2.optString("access")) && calls1.get() == 1, "fresh rotated token is reused without extra refresh");
        } finally {
            gw1.stop();
        }

        // 3b. 提前滚续失败（如 503）：不中断业务、降级返回旧有效 access，且退避期内不重复刷
        Path f2 = root.resolve("ahead-fail-fallback.json");
        JSONObject a2 = oauthAccount("wb2", agedAccess, "r-aged-2", agedExp, now + 29 * 86400_000L);
        GatewayServer gw2 = MultiAccountGatewayOfflineTest.gateway(
                MultiAccountGatewayOfflineTest.config(new JSONArray().put(wbProvider("workbuddy", new JSONArray().put(a2)))), f2);
        AtomicInteger calls2 = new AtomicInteger();
        gw2.setTokenRefreshForTests((snap, force) -> {
            calls2.incrementAndGet();
            throw new WorkBuddyAuth.Failure("refresh HTTP 503", false, 503, 0, false);
        });
        try {
            JSONObject r1 = ensure(gw2, "workbuddy", a2);
            check(agedAccess.equals(r1.optString("access")), "failed ahead renewal falls back to still-valid access token");
            check(calls2.get() == 1, "first ahead attempt ran once");
            JSONObject r2 = ensure(gw2, "workbuddy", a2);
            check(agedAccess.equals(r2.optString("access")) && calls2.get() == 1,
                    "backoff suppresses repeated ahead refresh while old token stays usable");
        } finally {
            gw2.stop();
        }

        // 3c. 提前滚续返回相同 token：免写盘 + 进入退避防死循环 (plugins#1670)
        Path f3 = root.resolve("ahead-same.json");
        JSONObject a3 = oauthAccount("wb3", agedAccess, "r-aged-3", agedExp, now + 29 * 86400_000L);
        GatewayServer gw3 = MultiAccountGatewayOfflineTest.gateway(
                MultiAccountGatewayOfflineTest.config(new JSONArray().put(wbProvider("workbuddy", new JSONArray().put(a3)))), f3);
        AtomicInteger calls3 = new AtomicInteger();
        gw3.setTokenRefreshForTests((snap, force) -> {
            calls3.incrementAndGet();
            return new JSONObject(snap.toString());
        });
        AtomicInteger diskWrites = new AtomicInteger();
        GatewayServer.setConfigWriteHookForTests(diskWrites::incrementAndGet);
        try {
            JSONObject r1 = ensure(gw3, "workbuddy", a3);
            check(agedAccess.equals(r1.optString("access")), "same-token refresh returns current token");
            check(diskWrites.get() == 0, "same-token refresh must not rewrite config file");
            ensure(gw3, "workbuddy", a3);
            check(calls3.get() == 1, "same-token ahead renewal backs off instead of looping");
        } finally {
            GatewayServer.setConfigWriteHookForTests(null);
            gw3.stop();
        }
    }

    // ------------------------------------------------------------------ 4: TokenMaintenance 后台主动续期

    private static void verifyTokenMaintenanceForWorkBuddy(Path root) throws Exception {
        long now = System.currentTimeMillis();
        long nowSec = now / 1000L;
        String aged26hAccess = jwt(nowSec - 26 * 3600L, nowSec + 27 * 86400L);
        String nearEndAccess = jwt(nowSec - 20 * 86400L, nowSec + 8 * 86400L);
        String freshAccess = jwt(nowSec, nowSec + 28 * 86400L);

        // 4a-0. 方案 B：仅老化 26h 但还有 27 天寿命的号，后台 TokenMaintenance 绝不在夜间批量强刷（避免 Doze 撞网）；
        // 而距到期 <= 10 天（AHEAD_MS）的冷门号才会由后台兜底续期。
        Path fAged = root.resolve("maint-wb-aged-skip.json");
        JSONObject wbAged26h = oauthAccount("m0", aged26hAccess, "r-maint-0", (nowSec + 27 * 86400L) * 1000L, now + 29 * 86400_000L);
        GatewayServer gwAged = MultiAccountGatewayOfflineTest.gateway(
                MultiAccountGatewayOfflineTest.config(new JSONArray().put(wbProvider("workbuddy", new JSONArray().put(wbAged26h)))), fAged);
        AtomicInteger agedBgCalls = new AtomicInteger();
        gwAged.setTokenRefreshForTests((snap, force) -> {
            agedBgCalls.incrementAndGet();
            return WorkBuddyAuth.merge(snap, new JSONObject().put("accessToken", freshAccess).put("refreshToken", "r-maint-0b").put("expiresIn", 28 * 86400));
        });
        AtomicLong agedElapsed = new AtomicLong(1000L);
        try (TokenMaintenance maintAged = gwAged.newTokenMaintenance(() -> true, agedElapsed::get)) {
            maintAged.sweep();
            check(agedBgCalls.get() == 0, "background TokenMaintenance must NOT refresh 26h-aged WorkBuddy with 27d left");
            JSONObject fgRotated = ensure(gwAged, "workbuddy", wbAged26h);
            check(agedBgCalls.get() == 1 && freshAccess.equals(fgRotated.optString("access")),
                    "foreground active use still rolls 26h-aged WorkBuddy token");
        } finally {
            gwAged.stop();
        }

        Path f = root.resolve("maint-wb.json");
        JSONObject wb = oauthAccount("m1", nearEndAccess, "r-maint-1", (nowSec + 8 * 86400L) * 1000L, now + 10 * 86400_000L);
        GatewayServer gw = MultiAccountGatewayOfflineTest.gateway(
                MultiAccountGatewayOfflineTest.config(new JSONArray().put(wbProvider("workbuddy", new JSONArray().put(wb)))), f);
        AtomicInteger calls = new AtomicInteger();
        gw.setTokenRefreshForTests((snap, force) -> {
            calls.incrementAndGet();
            return WorkBuddyAuth.merge(snap, new JSONObject()
                    .put("accessToken", freshAccess)
                    .put("refreshToken", "r-maint-2")
                    .put("expiresIn", 28 * 86400));
        });
        AtomicBoolean online = new AtomicBoolean(false);
        AtomicLong elapsed = new AtomicLong(1000L);
        try (TokenMaintenance maint = gw.newTokenMaintenance(online::get, elapsed::get)) {
            maint.sweep();
            check(calls.get() == 0, "offline TokenMaintenance makes zero WorkBuddy refresh exchanges");
            online.set(true);
            elapsed.addAndGet(60_000L);
            maint.sweep();
            check(calls.get() == 1, "online TokenMaintenance refreshes WorkBuddy within 10d ahead window once");
            JSONObject persisted = new JSONObject(new String(Files.readAllBytes(f), StandardCharsets.UTF_8))
                    .getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0);
            check(freshAccess.equals(persisted.optString("access")) && "r-maint-2".equals(persisted.optString("refresh")),
                    "TokenMaintenance committed refreshed WorkBuddy tokens to disk");
        } finally {
            gw.stop();
        }

        // 4b. 后台刷新返回相同 token（免落盘）时必须走指数退避（2m -> 4m -> ...），绝不每 2 分钟死循环
        Path fSame = root.resolve("maint-wb-same.json");
        JSONObject wbSame = oauthAccount("m2", nearEndAccess, "r-same-1", (nowSec + 8 * 86400L) * 1000L, now + 10 * 86400_000L);
        GatewayServer gwSame = MultiAccountGatewayOfflineTest.gateway(
                MultiAccountGatewayOfflineTest.config(new JSONArray().put(wbProvider("workbuddy", new JSONArray().put(wbSame)))), fSame);
        AtomicInteger sameCalls = new AtomicInteger();
        gwSame.setTokenRefreshForTests((snap, force) -> {
            sameCalls.incrementAndGet();
            return new JSONObject(snap.toString());
        });
        AtomicLong sameElapsed = new AtomicLong(1000L);
        try (TokenMaintenance maintSame = gwSame.newTokenMaintenance(() -> true, sameElapsed::get)) {
            maintSame.sweep();
            check(sameCalls.get() == 1, "first unchanged WorkBuddy background refresh ran once");
            sameElapsed.addAndGet(60_000L);
            maintSame.sweep();
            check(sameCalls.get() == 1, "unchanged WorkBuddy backoff holds before 2m");
            sameElapsed.addAndGet(61_000L);
            maintSame.sweep();
            check(sameCalls.get() == 2, "second unchanged WorkBuddy refresh fires after 2m initial backoff");
            sameElapsed.addAndGet(121_000L);
            maintSame.sweep();
            check(sameCalls.get() == 2, "exponential backoff doubled to 4m (did not loop at 2m)");
            sameElapsed.addAndGet(121_000L);
            maintSame.sweep();
            check(sameCalls.get() == 3, "third unchanged WorkBuddy refresh fires after 4m doubled backoff");
        } finally {
            gwSame.stop();
        }
    }

    // ------------------------------------------------------------------ 5: >2 MiB 断连 401 探测 (unanswered)

    private static void verifyEdgeResetProbe(Path root) throws Exception {
        long now = System.currentTimeMillis();
        JSONObject acc = oauthAccount("edge1", "stale-access", "edge-refresh", now + 3600_000L, now + 86400_000L);
        JSONObject cfg = VendorPolicyGatewayHttpTest.config(wbProvider("workbuddy", new JSONArray().put(acc)));
        int origThreshold = GatewayServer.workBuddyEdgeProbeMinBytes;
        GatewayServer.workBuddyEdgeProbeMinBytes = 10; // 仅在测试中降低阈值以触发 >EDGE_READS 分支
        try {
            // 5a. 上游已收请求体后断连。账单探测只修复后续调用的凭据。
            AtomicInteger chatCalls = new AtomicInteger();
            AtomicInteger probeCalls = new AtomicInteger();
            AtomicInteger refreshCalls = new AtomicInteger();
            Path f1 = root.resolve("edge-recover.json");
            GatewayServer gw = MultiAccountGatewayOfflineTest.gateway(new JSONObject(cfg.toString()), f1);
            gw.setTokenRefreshForTests((snap, force) -> {
                refreshCalls.incrementAndGet();
                return WorkBuddyAuth.merge(snap, new JSONObject()
                        .put("accessToken", "renewed-access")
                        .put("refreshToken", "edge-refresh-2")
                        .put("expiresIn", 3600));
            });
            gw.setVendorConnectionsForTests(url -> {
                if (url.contains("/v2/chat/completions")) {
                    final int callNo = chatCalls.incrementAndGet();
                    return new HttpURLConnection(new URL(url)) {
                        @Override public void connect() { }
                        @Override public void disconnect() { }
                        @Override public boolean usingProxy() { return false; }
                        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                        @Override public int getResponseCode() throws IOException {
                            if (callNo == 1) throw new SocketException("Connection reset");
                            check("Bearer renewed-access".equals(getRequestProperty("Authorization")),
                                    "next independent call uses the refreshed access token");
                            return 200;
                        }
                        @Override public String getContentType() { return "text/event-stream"; }
                        @Override public InputStream getInputStream() {
                            return new ByteArrayInputStream(DeepSeekHarnessGatewayHttpTest.sse().getBytes(StandardCharsets.UTF_8));
                        }
                    };
                }
                if (url.contains("/billing/meter/get-user-resource-summary")) {
                    probeCalls.incrementAndGet();
                    return new HttpURLConnection(new URL(url)) {
                        @Override public void connect() { }
                        @Override public void disconnect() { }
                        @Override public boolean usingProxy() { return false; }
                        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                        @Override public int getResponseCode() { return 401; }
                        @Override public String getHeaderField(String name) {
                            return "WWW-Authenticate".equalsIgnoreCase(name) ? "Bearer realm=\"copilot\", error=\"invalid_token\"" : null;
                        }
                    };
                }
                throw new IOException("unexpected vendor url: " + url);
            });
            try {
                fi.iki.elonen.NanoHTTPD.Response resp = gw.serve(RoutingSetupOfflineTest.request(
                        "127.0.0.1", "/v1/chat/completions", "POST",
                        VendorPolicyGatewayHttpTest.body("workbuddy/deepseek-v4.1-flash", false).toString(), "fixture-auth"));
                try {
                    check(resp.getStatus().getRequestStatus() == 502, "lost inference response remains a transport failure");
                } finally {
                    resp.close();
                }
                check(probeCalls.get() == 1, "edge 401 probe ran once");
                check(refreshCalls.get() == 1, "refresh ran once after confirmed edge 401");
                check(chatCalls.get() == 1, "the sent inference was not replayed");
                try (fi.iki.elonen.NanoHTTPD.Response next = gw.serve(RoutingSetupOfflineTest.request(
                        "127.0.0.1", "/v1/chat/completions", "POST",
                        VendorPolicyGatewayHttpTest.body("workbuddy/deepseek-v4.1-flash", false).toString(), "fixture-auth"))) {
                    check(next.getStatus().getRequestStatus() == 200, "a separate call uses the saved credentials");
                }
                check(chatCalls.get() == 2 && probeCalls.get() == 1 && refreshCalls.get() == 1,
                        "the independent call needs no extra probe or refresh");
            } finally {
                gw.stop();
            }

            // 5b. 探测返回 200（非 token 失效）-> 严禁刷新与重发
            AtomicInteger chatCalls2 = new AtomicInteger();
            AtomicInteger refreshCalls2 = new AtomicInteger();
            Path f2 = root.resolve("edge-non401.json");
            GatewayServer gw2 = MultiAccountGatewayOfflineTest.gateway(new JSONObject(cfg.toString()), f2);
            gw2.setTokenRefreshForTests((snap, force) -> {
                refreshCalls2.incrementAndGet();
                return snap;
            });
            gw2.setVendorConnectionsForTests(url -> {
                if (url.contains("/v2/chat/completions")) {
                    return new HttpURLConnection(new URL(url)) {
                        @Override public void connect() { }
                        @Override public void disconnect() { }
                        @Override public boolean usingProxy() { return false; }
                        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                        @Override public int getResponseCode() throws IOException {
                            chatCalls2.incrementAndGet();
                            throw new SocketException("Connection reset");
                        }
                    };
                }
                if (url.contains("/billing/meter/get-user-resource-summary")) {
                    return new HttpURLConnection(new URL(url)) {
                        @Override public void connect() { }
                        @Override public void disconnect() { }
                        @Override public boolean usingProxy() { return false; }
                        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                        @Override public int getResponseCode() { return 200; }
                        @Override public InputStream getInputStream() {
                            return new ByteArrayInputStream("{\"code\":0,\"data\":{}}".getBytes(StandardCharsets.UTF_8));
                        }
                    };
                }
                throw new IOException("unexpected vendor url: " + url);
            });
            try {
                fi.iki.elonen.NanoHTTPD.Response resp = gw2.serve(RoutingSetupOfflineTest.request(
                        "127.0.0.1", "/v1/chat/completions", "POST",
                        VendorPolicyGatewayHttpTest.body("workbuddy/deepseek-v4.1-flash", false).toString(), "fixture-auth"));
                try {
                    check(resp.getStatus().getRequestStatus() != 200, "non-401 reset must fail without replay");
                } finally {
                    resp.close();
                }
                check(refreshCalls2.get() == 0 && chatCalls2.get() == 1,
                        "non-401 probe never refreshes or replays chat");
            } finally {
                gw2.stop();
            }
        } finally {
            GatewayServer.workBuddyEdgeProbeMinBytes = origThreshold;
        }
    }

    private static void verifyEmpty550Probe(Path root) throws Exception {
        long now = System.currentTimeMillis();
        for (String variant : new String[]{"confirmed", "healthy", "not_invalid_token", "nonempty", "unknown_body",
                "empty_sse", "empty_encoded", "conflicting_framing", "realm_not_error", "description_not_error",
                "duplicate_error", "unquoted_error"}) {
            boolean expectedProbe = !variant.equals("nonempty") && !variant.equals("unknown_body")
                    && !variant.equals("conflicting_framing");
            boolean expectedRefresh = java.util.Arrays.asList("confirmed", "empty_sse", "empty_encoded", "unquoted_error").contains(variant);
            JSONObject account = oauthAccount("edge550", "original-access", "edge550-refresh-" + variant, now + 3600000L, now + 86400000L);
            JSONObject alternate = oauthAccount("edge-other", "other-access", "edge-other-refresh", now + 3600000L, now + 86400000L);
            JSONArray accounts = new JSONArray().put(account);
            if (!expectedRefresh) accounts.put(alternate);
            JSONObject cfg = VendorPolicyGatewayHttpTest.config(wbProvider("workbuddy", accounts));
            AtomicInteger chats = new AtomicInteger(), probes = new AtomicInteger(), refreshes = new AtomicInteger();
            GatewayServer gw = MultiAccountGatewayOfflineTest.gateway(cfg, root.resolve("edge-550-" + variant + ".json"));
            gw.setTokenRefreshForTests((snapshot, force) -> {
                refreshes.incrementAndGet();
                check("edge550".equals(snapshot.optString("id")), "refresh stays on the rejected account");
                return WorkBuddyAuth.merge(snapshot, new JSONObject().put("accessToken", "recovered-access")
                        .put("refreshToken", "rotated-refresh").put("expiresIn", 3600));
            });
            gw.setVendorConnectionsForTests(url -> new HttpURLConnection(new URL(url)) {
                final boolean billing = url.getPath().contains("/billing/meter/get-user-resource-summary");
                int chatNumber;
                @Override public void connect() { }
                @Override public void disconnect() { }
                @Override public boolean usingProxy() { return false; }
                @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                @Override public int getResponseCode() {
                    if (billing) {
                        probes.incrementAndGet();
                        check("Bearer original-access".equals(getRequestProperty("Authorization")), "probe uses the rejected account");
                        return variant.equals("healthy") ? 200 : 401;
                    }
                    chatNumber = chats.incrementAndGet();
                    if (chatNumber == 1) return 550;
                    check(expectedRefresh && "Bearer recovered-access".equals(getRequestProperty("Authorization")),
                            "only the next independent request uses rotated credentials");
                    return 200;
                }
                @Override public String getHeaderField(String name) {
                    if (!billing && "Transfer-Encoding".equalsIgnoreCase(name) && variant.equals("conflicting_framing")) return "chunked";
                    if (!billing && "Content-Encoding".equalsIgnoreCase(name) && variant.equals("empty_encoded")) return "gzip";
                    if (!billing || !"WWW-Authenticate".equalsIgnoreCase(name)) return null;
                    switch (variant) {
                        case "realm_not_error": return "Bearer realm=\"invalid_token_docs\", error=\"insufficient_scope\"";
                        case "description_not_error": return "Bearer error_description=\"text, error=invalid_token\", error=\"insufficient_scope\"";
                        case "duplicate_error": return "Bearer error=\"invalid_token\", error=\"insufficient_scope\"";
                        case "unquoted_error": return "Bearer realm=\"copilot\", error=invalid_token";
                        default: return expectedRefresh ? "Bearer realm=\"copilot\", error=\"invalid_token\"" : null;
                    }
                }
                @Override public long getContentLengthLong() {
                    return variant.equals("conflicting_framing") || (expectedProbe && !variant.equals("healthy")) ? 0 : -1;
                }
                @Override public InputStream getErrorStream() {
                    if (variant.equals("healthy")) return new ByteArrayInputStream(new byte[0]);
                    if (variant.equals("nonempty")) return new ByteArrayInputStream(
                            "{\"error\":{\"message\":\"edge supplied a body\"}}".getBytes(StandardCharsets.UTF_8));
                    return null;
                }
                @Override public String getContentType() {
                    return chatNumber > 1 || variant.equals("empty_sse") || variant.equals("conflicting_framing")
                            ? "text/event-stream" : "application/json";
                }
                @Override public InputStream getInputStream() {
                    return new ByteArrayInputStream(DeepSeekHarnessGatewayHttpTest.sse().getBytes(StandardCharsets.UTF_8));
                }
            });
            try {
                String input = VendorPolicyGatewayHttpTest.body("workbuddy/deepseek-v4.1-flash", false).toString();
                try (fi.iki.elonen.NanoHTTPD.Response response = gw.serve(RoutingSetupOfflineTest.request(
                        "127.0.0.1", "/v1/chat/completions", "POST", input, "fixture-auth"))) {
                    check(response.getStatus().getRequestStatus() == 550, variant + ": original failure stays 550");
                }
                check(chats.get() == 1 && probes.get() == (expectedProbe ? 1 : 0)
                        && refreshes.get() == (expectedRefresh ? 1 : 0), variant + ": bounded probe, no inference replay" + " chats=" + chats.get() + " probes=" + probes.get() + " refreshes=" + refreshes.get());
                if (expectedRefresh) {
                    try (fi.iki.elonen.NanoHTTPD.Response response = gw.serve(RoutingSetupOfflineTest.request(
                            "127.0.0.1", "/v1/chat/completions", "POST", input, "fixture-auth"))) {
                        check(response.getStatus().getRequestStatus() == 200, "separate inference uses refreshed account");
                    }
                }
            } finally {
                gw.stop();
            }
        }
    }

    // ------------------------------------------------------------------ 6: 空 tool_calls 剥离 + 思考分片合并

    private static String readAll(InputStream in) throws IOException {
        try (InputStream s = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[512];
            int n;
            while ((n = s.read(buf)) >= 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static List<JSONObject> parseFrames(String sse) {
        List<JSONObject> out = new ArrayList<>();
        for (String block : sse.split("\n\n")) {
            String trimmed = block.trim();
            if (!trimmed.startsWith("data:")) continue;
            String payload = trimmed.substring(5).trim();
            if ("[DONE]".equals(payload)) continue;
            out.add(new JSONObject(payload));
        }
        return out;
    }

    private static void verifyStreamTidyAndCoalescing() throws Exception {
        // 6a. WorkBuddyFilterRefusalStream 剥离空 tool_calls: []，保留真实 tool_calls
        String emptyToolsWire =
                "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"hi\",\"tool_calls\":[]}}]}\n\n"
                + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\",\"tool_calls\":[]}}]}\n\n"
                + "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"ls\",\"arguments\":\"{}\"}}]}}]}\n\n"
                + "data: [DONE]\n\n";
        String tidied = readAll(new WorkBuddyFilterRefusalStream(new ByteArrayInputStream(emptyToolsWire.getBytes(StandardCharsets.UTF_8))));
        List<JSONObject> tidiedFrames = parseFrames(tidied);
        check(tidiedFrames.size() == 3, "3 frames preserved after tidy");
        check(!tidiedFrames.get(0).getJSONArray("choices").getJSONObject(0).getJSONObject("delta").has("tool_calls"),
                "empty tool_calls removed from reasoning delta");
        check(!tidiedFrames.get(1).getJSONArray("choices").getJSONObject(0).getJSONObject("delta").has("tool_calls"),
                "empty tool_calls removed from content delta");
        check(tidiedFrames.get(2).getJSONArray("choices").getJSONObject(0).getJSONObject("delta").getJSONArray("tool_calls").length() == 1,
                "real tool_calls preserved");

        // 6b. WorkBuddyReasoningCoalesceStream 合并密集小思考分片 + 按大小/时间窗切分 + 保留 extra_fields
        StringBuilder dense = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            JSONObject delta = new JSONObject()
                    .put("content", "")
                    .put("reasoning_content", "p" + i + "-")
                    .put("tool_calls", new JSONArray());
            if (i == 0) delta.put("role", "assistant");
            dense.append("data: ").append(new JSONObject()
                    .put("id", "c2")
                    .put("object", "chat.completion.chunk")
                    .put("choices", new JSONArray().put(new JSONObject().put("index", 0).put("delta", delta).put("finish_reason", ""))))
                    .append("\n\n");
        }
        // 带 extra_fields 的帧必须独立透传不丢失
        dense.append("data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"sig\",\"extra_fields\":{\"reasoning_detail\":{\"content_signature\":\"s1\"}}}}]}\n\n");
        dense.append("data: {\"id\":\"c2\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}]}\n\n");
        dense.append("data: [DONE]\n\n");

        AtomicLong clock = new AtomicLong(1_000_000_000L);
        String coalesced = readAll(new WorkBuddyReasoningCoalesceStream(
                new ByteArrayInputStream(dense.toString().getBytes(StandardCharsets.UTF_8)),
                8192, 300L, clock::get));
        List<JSONObject> mergedFrames = parseFrames(coalesced);
        check(mergedFrames.size() == 4, "first reasoning frame flushes immediately + 19 collapsed into 1 + extra_fields + answer: got " + mergedFrames.size());
        JSONObject firstDelta = mergedFrames.get(0).getJSONArray("choices").getJSONObject(0).getJSONObject("delta");
        JSONObject secondDelta = mergedFrames.get(1).getJSONArray("choices").getJSONObject(0).getJSONObject("delta");
        check("assistant".equals(firstDelta.optString("role")), "first flushed reasoning frame retains role");
        check("p0-".equals(firstDelta.optString("reasoning_content")), "first reasoning chunk emitted immediately for 0ms TTFT");
        check(!firstDelta.has("tool_calls") && !secondDelta.has("tool_calls"), "coalesced frames omit empty tool_calls");
        StringBuilder expectedTail = new StringBuilder();
        for (int i = 1; i < 20; i++) expectedTail.append("p").append(i).append("-");
        check(expectedTail.toString().equals(secondDelta.optString("reasoning_content")),
                "subsequent 19 reasoning chunks coalesced byte-for-byte");
        check(mergedFrames.get(2).toString().contains("content_signature"), "extra_fields frame preserved intact");

        String reasoningChoice = "[{\"index\":0,\"delta\":{\"reasoning\":\"x\"}}]";
        String frameA = "data: {\"id\":\"a\",\"choices\":" + reasoningChoice + "}\n\n";
        String frameB = "data: {\"id\":\"b\",\"choices\":" + reasoningChoice + "}\n\n";
        String withLogprobs = frameB.replace("\"index\":0", "\"index\":0,\"logprobs\":{\"content\":[1]}");
        String changedEnvelope = frameA + frameA + frameB + withLogprobs;
        String preserved = readAll(new WorkBuddyReasoningCoalesceStream(
                new ByteArrayInputStream(changedEnvelope.getBytes(StandardCharsets.UTF_8))));
        List<JSONObject> preservedFrames = parseFrames(preserved);
        check(preservedFrames.size() == 4 && "b".equals(preservedFrames.get(2).optString("id"))
                        && preservedFrames.get(3).getJSONArray("choices").getJSONObject(0).has("logprobs"),
                "changes to frame metadata and choice extensions survive coalescing");

        // 6c. 按时间窗（300 ms）与长度阈值切分（首帧立即出，后续帧按 300ms 切分）
        AtomicLong tick = new AtomicLong(0L);
        String fourFrames =
                "data: {\"id\":\"c3\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"aaa\"}}]}\n\n"
                + "data: {\"id\":\"c3\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"bbb\"}}]}\n\n"
                + "data: {\"id\":\"c3\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"ccc\"}}]}\n\n"
                + "data: {\"id\":\"c3\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"ddd\"}}]}\n\n"
                + "data: [DONE]\n\n";
        String timed = readAll(new WorkBuddyReasoningCoalesceStream(
                new ByteArrayInputStream(fourFrames.getBytes(StandardCharsets.UTF_8)),
                8192, 300L, () -> tick.addAndGet(350_000_000L)));
        List<JSONObject> timedFrames = parseFrames(timed);
        check(timedFrames.size() == 3
                        && "aaa".equals(timedFrames.get(0).getJSONArray("choices").getJSONObject(0).getJSONObject("delta").optString("reasoning_content"))
                        && "bbbccc".equals(timedFrames.get(1).getJSONArray("choices").getJSONObject(0).getJSONObject("delta").optString("reasoning_content"))
                        && "ddd".equals(timedFrames.get(2).getJSONArray("choices").getJSONObject(0).getJSONObject("delta").optString("reasoning_content")),
                "first chunk immediate + clock >= 300ms flushes coalesced reasoning chunk: " + timedFrames);
    }

    // ------------------------------------------------------------------ 7: extError 与 request_id 透传 (0.2.47)

    private static void verifyExtErrorAndRequestId(Path root) throws Exception {
        // 7a. 单元测试：11133 拼入 extError.message / param / code，过滤 Request/Response，超 300 字符截断
        StringBuilder longMsg = new StringBuilder();
        for (int i = 0; i < 320; i++) longMsg.append('a');
        JSONObject raw11133 = new JSONObject()
                .put("code", 11133)
                .put("msg", "Invalid request parameters")
                .put("requestId", "wb-req-11133-xyz")
                .put("extError", new JSONObject()
                        .put("message", "empty tool_call id")
                        .put("param", "messages.3.tool_calls")
                        .put("code", "invalid_param")
                        .put("Request", new JSONObject().put("prompt", "SECRET_PROMPT_MUST_NOT_LEAK"))
                        .put("Response", new JSONObject().put("raw", "SECRET_RAW_MUST_NOT_LEAK")));
        JSONObject enriched = WorkBuddyFailure.enrichErrorEnvelope(new JSONObject(raw11133.toString()));
        check("Invalid request parameters: empty tool_call id (param messages.3.tool_calls, model provider's code invalid_param)"
                        .equals(enriched.optString("msg")),
                "extError message/param/code merged into msg: " + enriched.optString("msg"));
        check("wb-req-11133-xyz".equals(enriched.optString("request_id")),
                "request_id propagated alongside requestId: " + enriched);
        check(!enriched.toString().contains("SECRET_PROMPT_MUST_NOT_LEAK")
                        && !enriched.toString().contains("SECRET_RAW_MUST_NOT_LEAK"),
                "extError Request/Response stripped completely");

        JSONObject nested = new JSONObject().put("error", new JSONObject().put("extError", new JSONObject()
                .put("message", "parameter rejected").put("diagnostics", "PRIVATE_ECHO")));
        WorkBuddyFailure.stripUnsafeExtErrorPayloads(nested);
        check(!nested.toString().contains("PRIVATE_ECHO") && nested.toString().contains("parameter rejected"),
                "nested extError retains only allowlisted scalar details");

        // 7b. 仅含无意义 extError.code=400001 且无 message/param 时不篡改 msg；超 300 字符加省略号
        JSONObject bare400001 = new JSONObject()
                .put("code", 11133)
                .put("msg", "Invalid request parameters")
                .put("extError", new JSONObject().put("code", 400001));
        check(WorkBuddyFailure.saidOf(bare400001) == null, "bare extError.code without message/param returns null");
        JSONObject clipped = WorkBuddyFailure.enrichErrorEnvelope(new JSONObject()
                .put("code", 11133)
                .put("msg", "Invalid request parameters")
                .put("extError", new JSONObject().put("message", longMsg.toString())));
        String clippedMsg = clipped.optString("msg");
        check(clippedMsg.endsWith("\u2026") && clippedMsg.length() < 340,
                "overlong extError.message clipped at 300 code points: len=" + clippedMsg.length());

        // 7c. 端到端 HTTP 环回：WorkBuddy Chat 返回 400 11133 + extError(含 Request 敏感回显)
        long now = System.currentTimeMillis();
        JSONObject acc = oauthAccount("err1", "err-access-secret-token", "err-refresh", now + 3600_000L, now + 86400_000L);
        JSONObject cfg = VendorPolicyGatewayHttpTest.config(wbProvider("workbuddy", new JSONArray().put(acc)));
        Path f = root.resolve("wb-exterror.json");
        GatewayServer gw = MultiAccountGatewayOfflineTest.gateway(cfg, f);
        gw.setVendorConnectionsForTests(url -> new HttpURLConnection(new URL(url)) {
            @Override public void connect() { }
            @Override public void disconnect() { }
            @Override public boolean usingProxy() { return false; }
            @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
            @Override public int getResponseCode() { return 400; }
            @Override public String getContentType() { return "application/json"; }
            @Override public InputStream getErrorStream() {
                return new ByteArrayInputStream(raw11133.toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        try {
            fi.iki.elonen.NanoHTTPD.Response resp = gw.serve(RoutingSetupOfflineTest.request(
                    "127.0.0.1", "/v1/chat/completions", "POST",
                    VendorPolicyGatewayHttpTest.body("workbuddy/deepseek-v4.1-flash", false).toString(), "fixture-auth"));
            String respBody;
            try {
                check(resp.getStatus().getRequestStatus() == 400, "400 status preserved");
                respBody = ResponsesGatewayOfflineTest.read(resp.getData());
            } finally {
                resp.close();
            }
            JSONObject respJson = new JSONObject(respBody);
            check(respJson.optString("msg").contains("empty tool_call id")
                            && respJson.optString("msg").contains("param messages.3.tool_calls")
                            && respJson.optString("msg").contains("model provider's code invalid_param"),
                    "HTTP 400 response msg enriched with extError details: " + respBody);
            check("wb-req-11133-xyz".equals(respJson.optString("request_id")),
                    "HTTP 400 response exposes request_id: " + respBody);
            check(!respBody.contains("SECRET_PROMPT_MUST_NOT_LEAK") && !respBody.contains("SECRET_RAW_MUST_NOT_LEAK"),
                    "HTTP 400 response strips extError Request/Response: " + respBody);
        } finally {
            gw.stop();
        }
    }

    // ------------------------------------------------------------------ 7: 防御审计 5 项修复回归

    private static void verifyDefenseAuditFixes(Path root) throws Exception {
        long now = System.currentTimeMillis();
        long nowSec = now / 1000L;

        // 7a (#5): 新 access 无 expiresIn/expiresAt 时不粘连旧 expires，且兼容秒级 expiresAt/refreshExpiresAt
        String oldAccess = jwt(nowSec - 30 * 86400L, nowSec - 60L);
        JSONObject expiredAcc = oauthAccount("exp1", oldAccess, "r-old-exp", (nowSec - 60L) * 1000L, (nowSec + 86400L) * 1000L);
        long freshExpSec = nowSec + 28 * 86400L;
        String newJwtAccess = jwt(nowSec, freshExpSec);
        JSONObject mergedNewJwt = WorkBuddyAuth.merge(expiredAcc, new JSONObject().put("accessToken", newJwtAccess));
        check(mergedNewJwt.optLong("expires", 0L) == freshExpSec * 1000L,
                "new JWT access without expiresIn must use new JWT exp instead of stale expires: " + mergedNewJwt.optLong("expires"));
        JSONObject mergedOpaqueAccess = WorkBuddyAuth.merge(expiredAcc, new JSONObject().put("accessToken", "opaque-fresh-access"));
        check(!mergedOpaqueAccess.has("expires"),
                "new opaque access without expiresIn must drop stale expires");
        long secEpoch = nowSec + 7200L;
        long secRefreshEpoch = nowSec + 30 * 86400L;
        JSONObject mergedSeconds = WorkBuddyAuth.merge(expiredAcc, new JSONObject()
                .put("accessToken", "opaque-sec-access")
                .put("expiresAt", secEpoch)
                .put("refreshExpiresAt", secRefreshEpoch));
        check(mergedSeconds.optLong("expires", 0L) == secEpoch * 1000L
                        && mergedSeconds.optLong("refreshExpiresAt", 0L) == secRefreshEpoch * 1000L,
                "second-precision expiresAt/refreshExpiresAt must normalize to ms");

        // 7b (#2): 按账号确定性 4h 抖动 + 后台(10d)与前台(24h/10d)临界点严格一致
        String long28d = jwt(nowSec - 22 * 3600L, nowSec + 27 * 86400L);
        java.util.Set<Long> distinctJitters = new java.util.HashSet<>();
        for (int i = 0; i < 8; i++) {
            long expMs = (nowSec + 27 * 86400L) * 1000L;
            JSONObject a = oauthAccount("jitter-acc-" + i, long28d, "r-j-" + i, expMs, now + 29 * 86400_000L);
            long j = WorkBuddyAuth.aheadJitterMs(a);
            check(j >= 0L && j < WorkBuddyAuth.AHEAD_JITTER_MAX_MS, "jitter bounded in [0, 4h): " + j);
            check(j == WorkBuddyAuth.aheadJitterMs(a), "jitter is deterministic per account");
            distinctJitters.add(j);
            long bgDeadline = WorkBuddyAuth.scheduledDeadlineMs(a, now);
            check(bgDeadline == expMs - (WorkBuddyAuth.AHEAD_MS + j),
                    "background deadline targets expires - (10d + jitter): " + bgDeadline);
            long fgAgedDeadline = WorkBuddyAuth.accessIssuedAtMs(a) + Math.max(WorkBuddyAuth.LEAD_MS, WorkBuddyAuth.AGED_MS - j);
            check(!WorkBuddyAuth.needsAheadRenewal(a, fgAgedDeadline - 1L), "foreground not due 1ms before 24h-jitter");
            check(WorkBuddyAuth.needsAheadRenewal(a, fgAgedDeadline), "foreground due exactly at 24h-jitter");
            check(WorkBuddyAuth.needsAheadRenewal(a, bgDeadline), "foreground also due at 10d+jitter window");
        }
        check(distinctJitters.size() >= 6, "accounts spread across jitter window: " + distinctJitters.size());

        // 7c (#1): 调度刷新在 reserveRefreshFence fsync 间隙断网触发 Deferred -> 零发包、精准撤销围栏、联网后恢复
        Path defDir = Files.createDirectory(root.resolve("deferred-fence"));
        Path defCfg = defDir.resolve("config.json");
        String agedAccess = jwt(nowSec - 26 * 3600L, nowSec + 27 * 86400L);
        String nearEndForDef = jwt(nowSec - 20 * 86400L, nowSec + 8 * 86400L);
        String freshAccess = jwt(nowSec, nowSec + 28 * 86400L);
        JSONObject defAcc = oauthAccount("def1", nearEndForDef, "r-deferred-unique", (nowSec + 8 * 86400L) * 1000L, now + 10 * 86400_000L);
        GatewayServer defGw = MultiAccountGatewayOfflineTest.gateway(
                MultiAccountGatewayOfflineTest.config(new JSONArray().put(wbProvider("workbuddy", new JSONArray().put(defAcc)))), defCfg);
        AtomicInteger defExchanges = new AtomicInteger();
        AtomicBoolean defOnline = new AtomicBoolean(true);
        AtomicLong defElapsed = new AtomicLong(1000L);
        defGw.setTokenRefreshForTests((snap, force) -> {
            defExchanges.incrementAndGet();
            return WorkBuddyAuth.merge(snap, new JSONObject()
                    .put("accessToken", freshAccess)
                    .put("refreshToken", "r-deferred-rotated")
                    .put("expiresIn", 28 * 86400));
        });
        AtomicBoolean droppedOnce = new AtomicBoolean(false);
        GatewayServer.setRefreshFenceSyncHookForTests(() -> {
            // 模拟预登记落盘同步期间手机突然断网，触发二次 requireCurrent() 抛 Deferred
            if (droppedOnce.compareAndSet(false, true)) defOnline.set(false);
        });
        try (TokenMaintenance maint = defGw.newTokenMaintenance(defOnline::get, defElapsed::get)) {
            maint.sweep();
            check(droppedOnce.get(), "sync hook triggered mid-reservation");
            check(defExchanges.get() == 0, "Deferred before send must send zero bytes, got " + defExchanges.get());
            boolean hitAfterDeferred = (Boolean) MultiAccountGatewayOfflineTest.invoke(
                    defGw, "refreshFenceHit", new Class<?>[]{String.class, String.class}, "workbuddy", "r-deferred-unique");
            check(!hitAfterDeferred, "Deferred before send must release its own reservation without poisoning fence");
            // 恢复联网后同一账号必须能顺利刷新成功
            GatewayServer.setRefreshFenceSyncHookForTests(null);
            defOnline.set(true);
            defElapsed.addAndGet(60_000L);
            maint.sweep();
            check(defExchanges.get() == 1, "account recovers and refreshes cleanly once network returns");
            JSONObject persisted = new JSONObject(new String(Files.readAllBytes(defCfg), StandardCharsets.UTF_8))
                    .getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0);
            check("r-deferred-rotated".equals(persisted.optString("refresh")), "recovered refresh committed new token");
        } finally {
            GatewayServer.setRefreshFenceSyncHookForTests(null);
            defGw.stop();
        }

        // 7d (#3): 按 provider 物理隔舱 + 诊断可见性（cline 围栏损坏绝不波及 workbuddy）
        Path isoDir = Files.createDirectory(root.resolve("fence-isolation"));
        Path isoCfg = isoDir.resolve("config.json");
        JSONObject isoWb = oauthAccount("iso1", agedAccess, "r-iso-wb-1", (nowSec + 27 * 86400L) * 1000L, now + 29 * 86400_000L);
        JSONObject clineProv = new JSONObject().put("id", "cline").put("protocol", "cline").put("enabled", true)
                .put("accounts", new JSONArray().put(new JSONObject().put("id", "c1").put("enabled", true)
                        .put("type", "oauth").put("token", "c-old").put("access", "c-old").put("refresh", "c-ref").put("expires", 1000L)));
        JSONObject isoRootCfg = VendorPolicyGatewayHttpTest.config(wbProvider("workbuddy", new JSONArray().put(isoWb)));
        isoRootCfg.getJSONArray("providers").put(clineProv);
        Files.write(isoDir.resolve("refresh-uncertain.cline.fence"), "corrupted-cline-line\n".getBytes(StandardCharsets.US_ASCII));
        GatewayServer isoGw = MultiAccountGatewayOfflineTest.gateway(isoRootCfg, isoCfg);
        isoGw.setTokenRefreshForTests((snap, force) -> WorkBuddyAuth.merge(snap, new JSONObject()
                .put("accessToken", freshAccess)
                .put("refreshToken", "r-iso-wb-2")
                .put("expiresIn", 28 * 86400)));
        try {
            boolean clineDamaged = (Boolean) MultiAccountGatewayOfflineTest.invoke(
                    isoGw, "refreshFenceDamaged", new Class<?>[]{String.class}, "cline");
            boolean wbDamaged = (Boolean) MultiAccountGatewayOfflineTest.invoke(
                    isoGw, "refreshFenceDamaged", new Class<?>[]{String.class}, "workbuddy");
            check(clineDamaged && !wbDamaged, "damaged cline compartment must not poison workbuddy compartment");
            JSONObject rotated = ensure(isoGw, "workbuddy", isoWb);
            check("r-iso-wb-2".equals(rotated.optString("refresh")), "workbuddy refreshes normally despite damaged cline fence");
            check(Files.isRegularFile(isoDir.resolve("refresh-uncertain.workbuddy.fence")),
                    "workbuddy writes to its own isolated compartment file");

            // 检查 /api/providers/diagnostics 暴露围栏状态且不泄露凭据/摘要
            fi.iki.elonen.NanoHTTPD.Response diagResp = isoGw.serve(RoutingSetupOfflineTest.request(
                    "127.0.0.1", "/api/providers/diagnostics", "GET", "", GatewayManagementCredential.get()));
            String diagBody = ResponsesGatewayOfflineTest.read(diagResp.getData());
            diagResp.close();
            check(diagResp.getStatus().getRequestStatus() == 200, "diagnostics endpoint returns 200");
            JSONObject diagJson = new JSONObject(diagBody);
            JSONObject summary = diagJson.optJSONObject("refreshFence");
            check(summary != null && summary.optBoolean("isolatedByProvider") && !summary.optBoolean("legacyDamaged")
                    && summary.optJSONArray("damagedProviders").toString().contains("cline"),
                    "diagnostics exposes per-provider fence summary: " + diagBody);
            JSONObject wbFence = null, clineFence = null;
            JSONArray provs = diagJson.getJSONArray("providers");
            for (int i = 0; i < provs.length(); i++) {
                JSONObject p = provs.getJSONObject(i);
                if ("workbuddy".equals(p.optString("provider"))) wbFence = p.optJSONObject("fence");
                if ("cline".equals(p.optString("provider"))) clineFence = p.optJSONObject("fence");
            }
            check(wbFence != null && wbFence.optInt("spent") == 1 && "ok".equals(wbFence.optString("status")) && !wbFence.optBoolean("damaged"),
                    "workbuddy fence diagnostic shows 1 spent & ok: " + wbFence);
            check(clineFence != null && clineFence.optBoolean("damaged") && "damaged".equals(clineFence.optString("status")),
                    "cline fence diagnostic reports damaged: " + clineFence);
            check(!diagBody.contains("r-iso-wb-1") && !diagBody.contains("r-iso-wb-2") && !diagBody.contains(freshAccess),
                    "diagnostics never leaks credentials");
        } finally {
            isoGw.stop();
        }

        // 7e (#4): syncWorkBuddyCatalog 逐账号隔离容错，单号失败不连坐健康账号并保留失败账号原目录
        Path catDir = Files.createDirectory(root.resolve("catalog-partial"));
        Path catCfgPath = catDir.resolve("config.json");
        JSONObject okAcc = oauthAccount("cat-ok", "tok-cat-ok", "r-cat-ok", now + 7200_000L, now + 86400_000L)
                .put("models", new JSONArray().put("old-ok-model"));
        JSONObject badAcc = oauthAccount("cat-bad", "tok-cat-bad", "r-cat-bad", now + 7200_000L, now + 86400_000L)
                .put("models", new JSONArray().put("kept-bad-model"));
        JSONObject catProv = wbProvider("workbuddy", new JSONArray().put(okAcc).put(badAcc))
                .put("models", new JSONArray().put("old-ok-model").put("kept-bad-model"));
        JSONObject catCfg = VendorPolicyGatewayHttpTest.config(catProv);
        GatewayServer catGw = MultiAccountGatewayOfflineTest.gateway(catCfg, catCfgPath);
        catGw.setVendorConnectionsForTests(url -> new HttpURLConnection(new URL(url)) {
            @Override public void connect() { }
            @Override public void disconnect() { }
            @Override public boolean usingProxy() { return false; }
            @Override public int getResponseCode() {
                String auth = getRequestProperty("Authorization");
                return "Bearer tok-cat-ok".equals(auth) ? 200 : 500;
            }
            @Override public InputStream getInputStream() {
                String auth = getRequestProperty("Authorization");
                String body = "Bearer tok-cat-ok".equals(auth)
                        ? "{\"code\":0,\"data\":{\"agents\":[{\"name\":\"cli\",\"models\":[\"fresh-ok-model\"]}],\"models\":[{\"id\":\"fresh-ok-model\",\"credits\":\"x1\"}]}}"
                        : "secret-sentinel-raw-500";
                return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
            }
        });
        try {
            fi.iki.elonen.NanoHTTPD.Response syncResp = catGw.serve(RoutingSetupOfflineTest.request(
                    "127.0.0.1", "/api/auth/workbuddy/sync-models", "POST", "{}", null));
            String syncBody = ResponsesGatewayOfflineTest.read(syncResp.getData());
            syncResp.close();
            check(syncResp.getStatus().getRequestStatus() == 200, "partial catalog sync succeeds with 200: " + syncBody);
            JSONObject syncJson = new JSONObject(syncBody);
            check(syncJson.optBoolean("ok") && syncJson.optBoolean("partial")
                    && syncJson.optInt("syncedAccounts") == 1 && syncJson.optInt("failedAccounts") == 1,
                    "partial sync reports 1 synced / 1 failed: " + syncBody);
            check(!syncBody.contains("secret-sentinel"), "partial sync never leaks raw upstream error");
            JSONObject savedProv = new JSONObject(new String(Files.readAllBytes(catCfgPath), StandardCharsets.UTF_8))
                    .getJSONArray("providers").getJSONObject(0);
            JSONArray savedAccs = savedProv.getJSONArray("accounts");
            check(savedAccs.getJSONObject(0).getJSONArray("models").toString().contains("fresh-ok-model"),
                    "healthy account updated to fresh catalog");
            check(savedAccs.getJSONObject(1).getJSONArray("models").toString().contains("kept-bad-model"),
                    "failed account preserved its prior catalog");
            check(savedProv.getJSONArray("models").toString().contains("fresh-ok-model")
                    && savedProv.getJSONArray("models").toString().contains("kept-bad-model"),
                    "provider union catalog contains both updated and retained models");
        } finally {
            catGw.stop();
        }

        // 7f (P2 budget gate): WorkBuddy 分舱达到 90%（3686/4096）高水位时暂停 24h/10d 提前续期，
        // 保留尾部 410 槽位给真正到期或 401 触发的必选刷新，且不影响 workbuddy-ai 独立分舱。
        Path budgetDir = Files.createDirectory(root.resolve("wb-ahead-budget"));
        Path budgetCfgPath = budgetDir.resolve("config.json");
        StringBuilder fullFence = new StringBuilder();
        for (int i = 0; i < 3686; i++) {
            fullFence.append("s workbuddy ").append(String.format(java.util.Locale.US, "%064x", i + 1)).append('\n');
        }
        Files.write(budgetDir.resolve("refresh-uncertain.workbuddy.fence"), fullFence.toString().getBytes(StandardCharsets.US_ASCII));
        long agedExpMs = (nowSec + 27 * 86400L) * 1000L;
        JSONObject agedWb = oauthAccount("wb-aged", agedAccess, "r-budget-1", agedExpMs, now + 29 * 86400_000L);
        JSONObject expiredWb = oauthAccount("wb-exp", agedAccess, "r-budget-exp", now - 60_000L, now + 29 * 86400_000L);
        JSONObject budgetRootCfg = VendorPolicyGatewayHttpTest.config(wbProvider("workbuddy", new JSONArray().put(agedWb).put(expiredWb)));
        GatewayServer budgetGw = MultiAccountGatewayOfflineTest.gateway(budgetRootCfg, budgetCfgPath);
        AtomicInteger budgetRefreshCalls = new AtomicInteger();
        budgetGw.setTokenRefreshForTests((snap, force) -> {
            budgetRefreshCalls.incrementAndGet();
            return WorkBuddyAuth.merge(snap, new JSONObject()
                    .put("accessToken", freshAccess)
                    .put("refreshToken", "r-budget-rotated-" + budgetRefreshCalls.get())
                    .put("expiresIn", 28 * 86400));
        });
        try {
            boolean wbBudget = (Boolean) MultiAccountGatewayOfflineTest.invoke(
                    budgetGw, "workBuddyAheadBudgetAvailable", new Class<?>[]{String.class}, "workbuddy");
            boolean wbaiBudget = (Boolean) MultiAccountGatewayOfflineTest.invoke(
                    budgetGw, "workBuddyAheadBudgetAvailable", new Class<?>[]{String.class}, "workbuddy-ai");
            check(!wbBudget && wbaiBudget, "workbuddy hits 90% ahead budget gate while workbuddy-ai remains open");

            // 1) 仍可用但满足提前续期的账号被预算闸门跳过，不消耗围栏槽位
            JSONObject kept = ensure(budgetGw, "workbuddy", agedWb);
            check(budgetRefreshCalls.get() == 0 && agedAccess.equals(kept.optString("access")),
                    "proactive ahead renewal skipped at 90% fence watermark");
            long deadline = (Long) MultiAccountGatewayOfflineTest.invoke(
                    budgetGw, "scheduledTokenDeadline", new Class<?>[]{String.class, JSONObject.class}, "workbuddy", agedWb);
            check(deadline == agedExpMs - WorkBuddyAuth.LEAD_MS,
                    "background scheduled deadline falls back to expires - LEAD_MS under 90% watermark: " + deadline);

            // 2) 真正已过期的账号仍可使用预留的 410 个槽位正常完成必选刷新
            JSONObject refreshed = ensure(budgetGw, "workbuddy", expiredWb);
            check(budgetRefreshCalls.get() == 1 && "r-budget-rotated-1".equals(refreshed.optString("refresh")),
                    "mandatory expiry refresh still succeeds using reserved tail fence slots");
        } finally {
            budgetGw.stop();
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("workbuddy-0254-parity-");
        try {
            verifyRefreshHeadersAndMerge();
            verifyAheadRenewalFallbackAndBackoff(root);
            verifyTokenMaintenanceForWorkBuddy(root);
            verifyEdgeResetProbe(root);
            verifyEmpty550Probe(root);
            verifyStreamTidyAndCoalescing();
            verifyExtErrorAndRequestId(root);
            verifyDefenseAuditFixes(root);
            check(IngressMemoryBudget.usedBytes() == 0, "HTTP resources and body budgets released");
            System.out.println("WorkBuddyPlugin0254ParityOfflineTest PASS checks=" + checks);
        } finally {
            NetworkPolicy.configure(null);
            MultiAccountGatewayOfflineTest.clean(root);
        }
    }
}
