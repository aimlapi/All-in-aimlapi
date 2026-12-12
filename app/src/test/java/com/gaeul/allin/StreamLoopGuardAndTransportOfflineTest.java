package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;

import javax.net.ssl.SSLException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * 第一批迁移定向回归验证：
 * 1) StreamLoopGuard 纯单测与多协议 SSE 环回熔断断流 + 账本归因（output_loop_detected / loop）；
 * 2) 弱网/代理/TLS 记录损坏零误伤冷却（不进入 RESTS / CommercialKeyPool 冷却，且同路兄弟账号跳过）；
 * 3) 对照组：真实已发送请求的上游 HTTP 502 故障仍保留既有冷却语义。
 */
public final class StreamLoopGuardAndTransportOfflineTest {
    private static int checks;

    private static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    private interface UpstreamScript {
        void handle(Socket client, String headers, String body) throws Exception;
    }

    private static final class LoopbackUpstream implements AutoCloseable {
        final ServerSocket socket;
        final Thread thread;
        final UpstreamScript script;
        volatile Throwable error;
        final List<String> seenBodies = Collections.synchronizedList(new ArrayList<String>());

        LoopbackUpstream(UpstreamScript script) throws Exception {
            this.script = script;
            this.socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            this.socket.setSoTimeout(500);
            this.thread = new Thread(this::serve, "loop-transport-upstream");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        int port() { return socket.getLocalPort(); }

        private void serve() {
            while (!socket.isClosed()) {
                try (Socket client = socket.accept()) {
                    client.setSoTimeout(10000);
                    InputStream in = client.getInputStream();
                    ByteArrayOutputStream hBuf = new ByteArrayOutputStream();
                    int state = 0, b;
                    while (state < 4 && (b = in.read()) != -1) {
                        hBuf.write(b);
                        if (b == '\r' && (state == 0 || state == 2)) state++;
                        else if (b == '\n' && (state == 1 || state == 3)) state++;
                        else state = (b == '\r') ? 1 : 0;
                    }
                    String headers = hBuf.toString("UTF-8");
                    int len = 0;
                    for (String line : headers.split("\r\n")) {
                        int col = line.indexOf(':');
                        if (col > 0 && "content-length".equalsIgnoreCase(line.substring(0, col).trim())) {
                            len = Integer.parseInt(line.substring(col + 1).trim());
                        }
                    }
                    byte[] bodyBytes = new byte[len];
                    int off = 0;
                    while (off < len) {
                        int n = in.read(bodyBytes, off, len - off);
                        if (n < 0) throw new EOFException();
                        off += n;
                    }
                    String body = new String(bodyBytes, StandardCharsets.UTF_8);
                    seenBodies.add(body);
                    script.handle(client, headers, body);
                } catch (java.net.SocketTimeoutException ignored) {
                } catch (Throwable t) {
                    if (!socket.isClosed()) error = t;
                }
            }
        }

        @Override
        public void close() throws Exception {
            socket.close();
            thread.join(5000);
            check(!thread.isAlive(), "loopback upstream exited cleanly");
            check(error == null, "loopback upstream unexpected error: " + error);
        }
    }

    private static void verifyLoopGuardUnit() throws Exception {
        // 1. 思考链短句反复循环触发熔断（256 单元窗口内不同句 <= 24）
        StreamLoopGuard thinkingGuard = new StreamLoopGuard();
        String[] phraseCycle = {
                "Now let me inspect the module.",
                "Writing the patch cleanly.",
                "Let me verify the logic.",
                "Okay proceeding now."
        };
        StreamLoopGuard.Trip tripped = null;
        for (int i = 0; i < 300; i++) {
            tripped = thinkingGuard.feed(phraseCycle[i % phraseCycle.length] + "\n", null);
            if (tripped != null) break;
        }
        check(tripped != null && tripped.reasoning && tripped.window == 256, "thinking repetition loop trips");
        check(tripped.diagnosticMessage().contains("thinking"), "diagnostic names channel cleanly");

        // 2. 正文超过 24 句的多行周期循环（exact cycle, period=26）触发精确周期熔断
        StreamLoopGuard cycleGuard = new StreamLoopGuard();
        List<String> block = new ArrayList<String>();
        for (int i = 0; i < 26; i++) {
            block.add("Unique repeating block sentence alpha number " + (char) ('A' + i) + " confirmed.");
        }
        tripped = null;
        for (int round = 0; round < 10 && tripped == null; round++) {
            for (String line : block) {
                tripped = cycleGuard.feed(null, line + "\n");
                if (tripped != null) break;
            }
        }
        check(tripped != null && !tripped.reasoning && tripped.cycle == 26, "exact repeating block cycle trips: " + (tripped == null ? "null" : tripped.cycle));

        // 3. 无标点长串复读（>64B 中文重复片段超出 2*4096 字符）触发 runOn 熔断
        StreamLoopGuard runOnGuard = new StreamLoopGuard();
        StringBuilder zhUnit = new StringBuilder("这一段毫无标点却不停原地重复的中文输出逻辑用来验证长周期自检是否能准确切断死循环 ");
        StringBuilder streamText = new StringBuilder();
        while (streamText.length() < 9000) streamText.append(zhUnit);
        tripped = null;
        for (int i = 0; i < streamText.length() && tripped == null; i += 256) {
            tripped = runOnGuard.feed(null, streamText.substring(i, Math.min(streamText.length(), i + 256)));
        }
        check(tripped != null && tripped.runOn && tripped.window >= 8192, "run-on Chinese loop trips");

        // 4. 正常代码/数字编号/HEX 表格/JSON null 内容绝不误杀
        StreamLoopGuard cleanGuard = new StreamLoopGuard();
        for (int i = 0; i < 320; i++) {
            String line = "0x" + Integer.toHexString(0x1000 + i) + " [" + i + "] -> " + "{ }\n";
            check(cleanGuard.feed(null, line) == null, "numeric/hex table must never trip at " + i);
            check(cleanGuard.feed(null, "1. item_" + i + " processed value_" + (i * 3) + "\n") == null, "distinct numbered code items never trip");
        }
        check(cleanGuard.feedSseJson(new JSONObject().put("choices", new JSONArray().put(
                new JSONObject().put("delta", new JSONObject().put("content", JSONObject.NULL))))) == null,
                "JSON NULL content must be ignored safely");
        char[] fillChars = new char[12000];
        Arrays.fill(fillChars, 'x');
        StreamLoopGuard fillGuard = new StreamLoopGuard();
        for (int i = 0; i < 64; i++) {
            check(fillGuard.feed(null, new String(fillChars)) == null, "single-char padding buffer never false-trips at " + i);
        }
    }

    private static void verifyStreamingLoopCutHttp(List<UsageLedger.Row> rows) throws Exception {
        // A. OpenAI Chat SSE 死循环：应提前切断上游连接、向客户端吐出 error 帧、账本记 502/loop/output_loop_detected
        CountDownLatch chatCut = new CountDownLatch(1);
        try (LoopbackUpstream upstream = new LoopbackUpstream((client, headers, body) -> {
            OutputStream out = client.getOutputStream();
            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.write("data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"Init.\"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                for (int i = 0; i < 400; i++) {
                    String line = "Looping thought step " + (i % 4) + ".\n";
                    String chunk = "data: " + new JSONObject().put("id", "1").put("choices", new JSONArray().put(
                            new JSONObject().put("index", 0).put("delta", new JSONObject().put("reasoning_content", line)))).toString() + "\n\n";
                    out.write(chunk.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(2);
                }
            } catch (IOException aborted) {
                chatCut.countDown();
            }
        })) {
            rows.clear();
            JSONObject cfg = new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "SYNTHETIC_AUTH"))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray().put(new JSONObject()
                            .put("id", "loopchat").put("protocol", "openai")
                            .put("baseUrl", "http://127.0.0.1:" + upstream.port() + "/v1")
                            .put("keys", new JSONArray().put("k-loop"))
                            .put("models", new JSONArray().put("m-loop"))));
            GatewayServer gw = RoutingSetupOfflineTest.server(cfg);
            try {
                // Direct OpenAI SSE stream (/v1/chat/completions)
                NanoHTTPD.Response resp = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST",
                        new JSONObject().put("model", "loopchat/m-loop").put("stream", true)
                                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                check(resp.getStatus().getRequestStatus() == 200, "SSE response starts 200");
                String sseOut = Audit53RegressionTest.body(resp);
                check(sseOut.contains("repetition loop") && sseOut.contains("\"error\""), "Chat SSE emitted loop abort error: " + sseOut);
                check(chatCut.await(5, TimeUnit.SECONDS), "Chat loop aborted upstream connection before sending all 400 chunks");

                // Translated OpenAI -> Anthropic (/v1/messages)
                CountDownLatch convertedCut = new CountDownLatch(1);
                try (LoopbackUpstream convUpstream = new LoopbackUpstream((client, h, b) -> {
                    OutputStream out = client.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                    try {
                        for (int i = 0; i < 400; i++) {
                            String line = "Repeated answer token phrase.\n";
                            String chunk = "data: " + new JSONObject().put("id", "2").put("choices", new JSONArray().put(
                                    new JSONObject().put("index", 0).put("delta", new JSONObject().put("content", line)))).toString() + "\n\n";
                            out.write(chunk.getBytes(StandardCharsets.UTF_8));
                            out.flush();
                            Thread.sleep(2);
                        }
                    } catch (IOException aborted) {
                        convertedCut.countDown();
                    }
                })) {
                    cfg.getJSONArray("providers").getJSONObject(0).put("baseUrl", "http://127.0.0.1:" + convUpstream.port() + "/v1");
                    NanoHTTPD.Response anthResp = Audit53RegressionTest.request(gw, "/v1/messages", "POST",
                            new JSONObject().put("model", "loopchat/m-loop").put("max_tokens", 128).put("stream", true)
                                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                    String anthOut = Audit53RegressionTest.body(anthResp);
                    check(anthOut.contains("event: error") && anthOut.contains("repetition loop") && !anthOut.contains("event: message_stop"),
                            "Converted Anthropic SSE emitted error without message_stop: " + anthOut);
                    check(convertedCut.await(5, TimeUnit.SECONDS), "Converted Anthropic loop aborted upstream connection");
                }
            } finally {
                gw.stop();
            }
            check(rows.size() >= 1 && "output_loop_detected".equals(rows.get(0).effectiveFailureReason())
                    && "loop".equals(rows.get(0).effectiveFailureCause()),
                    "Ledger recorded output_loop_detected / loop: " + (rows.isEmpty() ? "empty" : rows.get(0).failureReason + "/" + rows.get(0).transportKind));
        }

        // B. Native Anthropic SSE 死循环（通过 NativeAnthropicStream 直接透传）
        CountDownLatch nativeAnthCut = new CountDownLatch(1);
        try (LoopbackUpstream anthUpstream = new LoopbackUpstream((client, h, b) -> {
            OutputStream out = client.getOutputStream();
            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.write(("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"claude\"}}\n\n"
                    + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                for (int i = 0; i < 400; i++) {
                    String ev = "event: content_block_delta\ndata: " + new JSONObject().put("type", "content_block_delta")
                            .put("index", 0).put("delta", new JSONObject().put("type", "text_delta").put("text", "Stuck repeating sentence.\n")).toString() + "\n\n";
                    out.write(ev.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(2);
                }
            } catch (IOException aborted) {
                nativeAnthCut.countDown();
            }
        })) {
            JSONObject cfg = new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "SYNTHETIC_AUTH"))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray().put(new JSONObject()
                            .put("id", "loopanth").put("protocol", "anthropic")
                            .put("baseUrl", "http://127.0.0.1:" + anthUpstream.port() + "/v1")
                            .put("keys", new JSONArray().put("k-anth"))
                            .put("models", new JSONArray().put("claude-loop"))));
            GatewayServer gw = RoutingSetupOfflineTest.server(cfg);
            try {
                NanoHTTPD.Response resp = Audit53RegressionTest.request(gw, "/v1/messages", "POST",
                        new JSONObject().put("model", "loopanth/claude-loop").put("max_tokens", 128).put("stream", true)
                                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                String out = Audit53RegressionTest.body(resp);
                check(out.contains("event: error") && out.contains("repetition loop") && !out.contains("event: message_stop"),
                        "Native Anthropic SSE emitted loop error without message_stop: " + out);
                check(nativeAnthCut.await(5, TimeUnit.SECONDS), "Native Anthropic loop closed upstream early");
            } finally {
                gw.stop();
            }
        }

        // C. Native Responses SSE 死循环（/v1/responses 直通）
        CountDownLatch respCut = new CountDownLatch(1);
        try (LoopbackUpstream rUpstream = new LoopbackUpstream((client, h, b) -> {
            OutputStream out = client.getOutputStream();
            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.write("event: response.created\ndata: {\"type\":\"response.created\",\"response\":{\"id\":\"r1\",\"object\":\"response\",\"status\":\"in_progress\",\"output\":[]}}\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                for (int i = 0; i < 400; i++) {
                    String ev = "event: response.output_text.delta\ndata: " + new JSONObject().put("type", "response.output_text.delta")
                            .put("item_id", "item_1").put("output_index", 0).put("content_index", 0)
                            .put("delta", "Responses repeating unit.\n").toString() + "\n\n";
                    out.write(ev.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(2);
                }
            } catch (IOException aborted) {
                respCut.countDown();
            }
        })) {
            JSONObject cfg = new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "SYNTHETIC_AUTH"))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray().put(new JSONObject()
                            .put("id", "loopresp").put("protocol", "responses")
                            .put("baseUrl", "http://127.0.0.1:" + rUpstream.port() + "/v1")
                            .put("keys", new JSONArray().put("k-resp"))
                            .put("models", new JSONArray().put("resp-loop"))));
            GatewayServer gw = RoutingSetupOfflineTest.server(cfg);
            try {
                NanoHTTPD.Response resp = Audit53RegressionTest.request(gw, "/v1/responses", "POST",
                        new JSONObject().put("model", "loopresp/resp-loop").put("stream", true)
                                .put("input", "hi").toString());
                String out = Audit53RegressionTest.body(resp);
                check(out.contains("event: response.failed") && out.contains("repetition loop"),
                        "Native Responses SSE emitted response.failed on loop: " + out);
                check(respCut.await(5, TimeUnit.SECONDS), "Native Responses loop closed upstream early");
            } finally {
                gw.stop();
            }
        }
    }

    private static HttpURLConnection okChatConnection(String urlString) throws Exception {
        URL u = new URL(urlString);
        byte[] ok = "{\"id\":\"ok\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"recovered\"},\"finish_reason\":\"stop\"}]}".getBytes(StandardCharsets.UTF_8);
        return new HttpURLConnection(u) {
            @Override public void connect() { }
            @Override public void disconnect() { }
            @Override public boolean usingProxy() { return false; }
            @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
            @Override public int getResponseCode() { return 200; }
            @Override public InputStream getInputStream() { return new ByteArrayInputStream(ok); }
            @Override public InputStream getErrorStream() { return null; }
        };
    }

    private static void verifyTransportNonCoolingAndFastSkip() throws Exception {
        // 1. 订阅账号池 [acctpool (3账号), backup (商业key)]：
        // acct-1 遇发包前 TLS bad record MAC -> 仅尝试 acct-1 一次，同路径 acct-2/acct-3 直接跳过，切给 backup 成功；
        // 且 acct-1 不被写入 RESTS，网络恢复后立即可用！
        check(FailureLayers.isTlsRecordMessage("remote error: tls: bad record MAC"), "TLS bad record MAC helper matches");
        check(FailureLayers.transport(new IOException("tls: received record with version 0000")) == FailureLayers.Kind.TLS, "TLS wrapped IOException -> TLS");

        AtomicBoolean failPrimaryTls = new AtomicBoolean(true);
        AtomicInteger primaryOpens = new AtomicInteger();
        AtomicInteger backupOpens = new AtomicInteger();

        JSONArray accounts = new JSONArray()
                .put(new JSONObject().put("id", "p1").put("uid", "u1").put("token", "tok-1").put("enabled", true))
                .put(new JSONObject().put("id", "p2").put("uid", "u2").put("token", "tok-2").put("enabled", true))
                .put(new JSONObject().put("id", "p3").put("uid", "u3").put("token", "tok-3").put("enabled", true));
        JSONObject pPrimary = new JSONObject()
                .put("id", "workpool").put("protocol", "openai")
                .put("baseUrl", "https://primary.example.invalid/v1")
                .put("accountRouting", "order")
                .put("models", new JSONArray().put("m"))
                .put("accounts", accounts);
        JSONObject pBackup = new JSONObject()
                .put("id", "backuppool").put("protocol", "openai")
                .put("baseUrl", "https://backup.example.invalid/v1")
                .put("keys", new JSONArray().put("bk-1"))
                .put("models", new JSONArray().put("m"));
        JSONObject cfg = new JSONObject()
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "SYNTHETIC_AUTH"))
                .put("privacy", new JSONObject().put("enabled", false))
                .put("routing", new JSONObject().put("groupsEnabled", true))
                .put("failover", new JSONObject().put("enabled", true).put("maxTargets", 4).put("maxAttempts", 8))
                .put("providers", new JSONArray().put(pPrimary).put(pBackup))
                .put("groups", new JSONArray().put(new JSONObject().put("id", "g").put("strategy", "order")
                        .put("targets", new JSONArray().put("workpool/m").put("backuppool/m"))));

        GatewayServer gw = RoutingSetupOfflineTest.server(cfg);
        gw.setVendorConnectionsForTests(url -> {
            if (url.contains("primary.example.invalid")) {
                primaryOpens.incrementAndGet();
                if (failPrimaryTls.get()) {
                    throw new SSLException("decryption failed or bad record MAC");
                }
                try { return okChatConnection(url); } catch (Exception e) { throw new IOException(e); }
            }
            if (url.contains("backup.example.invalid")) {
                backupOpens.incrementAndGet();
                try { return okChatConnection(url); } catch (Exception e) { throw new IOException(e); }
            }
            throw new IOException("unexpected url " + url);
        });
        try {
            JSONObject chatReq = new JSONObject().put("model", "group/g")
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "ping")));

            NanoHTTPD.Response r1 = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST", chatReq.toString());
            check(r1.getStatus().getRequestStatus() == 200, "TLS failure falls back to backup and succeeds: " + r1.getStatus().getRequestStatus());
            Audit53RegressionTest.body(r1);
            check(primaryOpens.get() == 1 && backupOpens.get() == 1,
                    "unreached primary skipped sibling accounts immediately: primary=" + primaryOpens.get() + " backup=" + backupOpens.get());

            // 确认 primary 账号未进 RESTS 冷却，网络恢复后下一请求直达 primary 成功
            failPrimaryTls.set(false);
            primaryOpens.set(0);
            backupOpens.set(0);
            NanoHTTPD.Response r2 = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST", chatReq.toString());
            check(r2.getStatus().getRequestStatus() == 200, "recovered primary serves 200 immediately");
            Audit53RegressionTest.body(r2);
            check(primaryOpens.get() == 1 && backupOpens.get() == 0,
                    "recovered primary was NOT resting in RESTS: primary=" + primaryOpens.get() + " backup=" + backupOpens.get());
        } finally {
            gw.stop();
        }

        // 2. 商业密钥池 [tlsrelay (k1, k2), goodrelay (k3)]：
        // tlsrelay 在发包前遇代理/TLS 损坏 -> 不冷却 tlsrelay/k1/k2，直接切到 goodrelay；恢复后 tlsrelay 立即可用！
        AtomicBoolean failCommercialTls = new AtomicBoolean(true);
        AtomicInteger tlsRelayOpens = new AtomicInteger();
        AtomicInteger goodRelayOpens = new AtomicInteger();
        JSONObject commCfg = new JSONObject()
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "SYNTHETIC_AUTH"))
                .put("privacy", new JSONObject().put("enabled", false))
                .put("routing", new JSONObject().put("groupsEnabled", true))
                .put("failover", new JSONObject().put("enabled", true).put("maxTargets", 4).put("maxAttempts", 8))
                .put("providers", new JSONArray()
                        .put(new JSONObject().put("id", "tlsrelay").put("protocol", "openai")
                                .put("baseUrl", "https://tlsrelay.example.invalid/v1")
                                .put("keys", new JSONArray().put("k1").put("k2")).put("models", new JSONArray().put("m")))
                        .put(new JSONObject().put("id", "goodrelay").put("protocol", "openai")
                                .put("baseUrl", "https://goodrelay.example.invalid/v1")
                                .put("keys", new JSONArray().put("k3")).put("models", new JSONArray().put("m"))))
                .put("groups", new JSONArray().put(new JSONObject().put("id", "cg").put("strategy", "order")
                        .put("targets", new JSONArray().put("tlsrelay/m").put("goodrelay/m"))));
        GatewayServer gwComm = RoutingSetupOfflineTest.server(commCfg);
        gwComm.setVendorConnectionsForTests(url -> {
            if (url.contains("tlsrelay.example.invalid")) {
                tlsRelayOpens.incrementAndGet();
                if (failCommercialTls.get()) {
                    throw new IOException("proxyconnect tcp: dial EPROTO bad record MAC");
                }
                try { return okChatConnection(url); } catch (Exception e) { throw new IOException(e); }
            }
            goodRelayOpens.incrementAndGet();
            try { return okChatConnection(url); } catch (Exception e) { throw new IOException(e); }
        });
        try {
            JSONObject chatReq = new JSONObject().put("model", "group/cg")
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "ping")));
            NanoHTTPD.Response c1 = Audit53RegressionTest.request(gwComm, "/v1/chat/completions", "POST", chatReq.toString());
            check(c1.getStatus().getRequestStatus() == 200, "commercial TLS/proxy failure fell back cleanly");
            Audit53RegressionTest.body(c1);
            check(tlsRelayOpens.get() == 1 && goodRelayOpens.get() == 1,
                    "commercial proxy/TLS skips second key and routes to backup: tls=" + tlsRelayOpens.get() + " good=" + goodRelayOpens.get());

            failCommercialTls.set(false);
            tlsRelayOpens.set(0);
            goodRelayOpens.set(0);
            NanoHTTPD.Response c2 = Audit53RegressionTest.request(gwComm, "/v1/chat/completions", "POST", chatReq.toString());
            check(c2.getStatus().getRequestStatus() == 200, "commercial tlsrelay recovered");
            Audit53RegressionTest.body(c2);
            check(tlsRelayOpens.get() == 1 && goodRelayOpens.get() == 0,
                    "commercial tlsrelay was NOT cooled after local TLS/proxy failure: tls=" + tlsRelayOpens.get());
        } finally {
            gwComm.stop();
        }

        // 3. 真实 getOutputStream() 阶段抛错（out.sent 已被置位后才握手失败）：
        // 3a. 商业中继在 getOutputStream() 遇 bad record MAC -> 仍识别为本机 TLS 损坏，免冷却直切 goodrelay，恢复后立即可用；
        // 3b. 商业中继在 getOutputStream() 遇普通域名 NXDOMAIN -> 非本机代理/TLS 损坏，必须正常冷却，后续请求直走 goodrelay！
        AtomicBoolean failStreamBadMac = new AtomicBoolean(true);
        AtomicInteger macOpens = new AtomicInteger();
        AtomicInteger macBackupOpens = new AtomicInteger();
        GatewayServer gwMac = RoutingSetupOfflineTest.server(commCfg);
        gwMac.setVendorConnectionsForTests(url -> {
            if (url.contains("tlsrelay.example.invalid")) {
                macOpens.incrementAndGet();
                if (failStreamBadMac.get()) {
                    return new java.net.HttpURLConnection(new java.net.URL(url)) {
                        @Override public void connect() { }
                        @Override public void disconnect() { }
                        @Override public boolean usingProxy() { return false; }
                        @Override public java.io.OutputStream getOutputStream() throws IOException {
                            throw new javax.net.ssl.SSLException("remote error: tls: bad record MAC");
                        }
                    };
                }
                try { return okChatConnection(url); } catch (Exception e) { throw new IOException(e); }
            }
            macBackupOpens.incrementAndGet();
            try { return okChatConnection(url); } catch (Exception e) { throw new IOException(e); }
        });
        try {
            JSONObject chatReq = new JSONObject().put("model", "group/cg")
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "ping")));
            NanoHTTPD.Response r1 = Audit53RegressionTest.request(gwMac, "/v1/chat/completions", "POST", chatReq.toString());
            check(r1.getStatus().getRequestStatus() == 200, "commercial getOutputStream bad record MAC fell back");
            Audit53RegressionTest.body(r1);
            check(macOpens.get() == 1 && macBackupOpens.get() == 1,
                    "commercial getOutputStream bad record MAC skipped k2 and hit backup: mac=" + macOpens.get() + " backup=" + macBackupOpens.get());
            failStreamBadMac.set(false);
            macOpens.set(0);
            macBackupOpens.set(0);
            NanoHTTPD.Response r2 = Audit53RegressionTest.request(gwMac, "/v1/chat/completions", "POST", chatReq.toString());
            check(r2.getStatus().getRequestStatus() == 200, "commercial getOutputStream bad record MAC recovered");
            Audit53RegressionTest.body(r2);
            check(macOpens.get() == 1 && macBackupOpens.get() == 0,
                    "commercial relay was NOT cooled after getOutputStream bad record MAC: mac=" + macOpens.get());
        } finally {
            gwMac.stop();
        }

        // 3b. 商业中继普通 DNS 失效（NXDOMAIN）必须冷却，避免每次请求都反复撞死站（对齐 magpie unreached.go）
        AtomicInteger deadDnsOpens = new AtomicInteger();
        AtomicInteger liveBackupOpens = new AtomicInteger();
        GatewayServer gwDeadDns = RoutingSetupOfflineTest.server(commCfg);
        gwDeadDns.setVendorConnectionsForTests(url -> {
            if (url.contains("tlsrelay.example.invalid")) {
                deadDnsOpens.incrementAndGet();
                return new java.net.HttpURLConnection(new java.net.URL(url)) {
                    @Override public void connect() { }
                    @Override public void disconnect() { }
                    @Override public boolean usingProxy() { return false; }
                    @Override public java.io.OutputStream getOutputStream() throws IOException {
                        throw new java.net.UnknownHostException("dead-relay.example.invalid");
                    }
                };
            }
            liveBackupOpens.incrementAndGet();
            try { return okChatConnection(url); } catch (Exception e) { throw new IOException(e); }
        });
        try {
            JSONObject chatReq = new JSONObject().put("model", "group/cg")
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "ping")));
            NanoHTTPD.Response d1 = Audit53RegressionTest.request(gwDeadDns, "/v1/chat/completions", "POST", chatReq.toString());
            check(d1.getStatus().getRequestStatus() == 200, "dead DNS commercial relay fell back to backup");
            Audit53RegressionTest.body(d1);
            deadDnsOpens.set(0);
            liveBackupOpens.set(0);
            NanoHTTPD.Response d2 = Audit53RegressionTest.request(gwDeadDns, "/v1/chat/completions", "POST", chatReq.toString());
            check(d2.getStatus().getRequestStatus() == 200, "second request succeeded via backup");
            Audit53RegressionTest.body(d2);
            check(deadDnsOpens.get() == 0 && liveBackupOpens.get() == 1,
                    "dead DNS commercial relay WAS cooled instead of retried every turn: dead=" + deadDnsOpens.get() + " backup=" + liveBackupOpens.get());
        } finally {
            gwDeadDns.stop();
        }
    }

    public static void main(String[] args) throws Exception {
        String spaces = String.join("", Collections.nCopies(32767, " "));
        StreamLoopGuard guard = new StreamLoopGuard();
        check(guard.arguments("one", spaces, true) == null, "below limit");
        check(guard.arguments("two", " ", true) == null, "interleaved calls isolated");
        check(guard.arguments("one", "\\u00", true) == null && guard.arguments("one", "0a", true) != null,
                "split Unicode whitespace escape reaches limit");
        check(guard.arguments("code", spaces + "\\\\n ", true) == null, "literal backslash is significant");
        check(guard.arguments("raw", spaces + "\\n", false) == null, "raw custom input is not JSON");
        JSONObject block = new JSONObject().put("type","content_block_delta").put("index",1)
                .put("delta",new JSONObject().put("type","input_json_delta").put("partial_json",spaces+" "));
        check(guard.feedSseJson(block) != null, "Messages stops blank arguments");
        for (String type : new String[]{"response.function_call_arguments.delta","response.custom_tool_call_input.delta"}) {
            check(guard.feedSseJson(new JSONObject().put("type",type).put("delta",spaces+" ")) != null, type);
        }
        JSONObject call = new JSONObject().put("function", new JSONObject().put("arguments", spaces + "\t"));
        JSONObject delta = new JSONObject().put("tool_calls",new JSONArray().put(call));
        check(guard.feedSseJson(new JSONObject().put("choices",new JSONArray().put(new JSONObject().put("delta",delta)))) != null,
                "Chat stops blank arguments");
        JSONObject blank = new JSONObject().put("type","response.function_call_arguments.delta").put("delta",spaces);
        String wire = "data: " + blank + "\n\ndata: " + blank.put("delta"," ") + "\n\n";
        NativeResponseLifecycle lifecycle = new NativeResponseLifecycle(null,System.currentTimeMillis(),null);
        try (java.io.InputStream nativeStream = lifecycle.wrapSse(new java.io.ByteArrayInputStream(
                wire.getBytes(java.nio.charset.StandardCharsets.UTF_8)), null, status -> {})) {
            byte[] buffer = new byte[127];
            try {
                while (nativeStream.read(buffer) != -1) { }
                throw new AssertionError("native passthrough must stop blank tool deltas");
            } catch (java.io.IOException expected) {
                check(expected.getMessage().contains("32768"), "native passthrough diagnostic");
            }
        }
        Path dir = Files.createTempDirectory("loop-transport-");
        List<UsageLedger.Row> rows = Collections.synchronizedList(new ArrayList<UsageLedger.Row>());
        try {
            UsageLedger.init(dir.toFile());
            UsageLedger.setHooks(rows::add);
            verifyLoopGuardUnit();
            verifyStreamingLoopCutHttp(rows);
            verifyTransportNonCoolingAndFastSkip();
            System.out.println("StreamLoopGuardAndTransportOfflineTest PASS checks=" + checks);
        } finally {
            UsageLedger.setHooks(null);
            Method close = UsageLedger.class.getDeclaredMethod("closeWriter");
            close.setAccessible(true);
            close.invoke(null);
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException e) { throw new RuntimeException(e); }
                });
            }
        }
    }
}
