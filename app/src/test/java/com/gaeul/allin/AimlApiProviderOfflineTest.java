package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** AI/ML API preset: shipped entry, catalog filtering, probe hosts and credential boundaries. */
public final class AimlApiProviderOfflineTest {
    static int checks;
    static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    static final String HOST = "api.aimlapi.com", KEY = "synthetic-aimlapi-key";

    /** One-shot loopback HTTP server that records request heads. */
    static final class Upstream implements AutoCloseable {
        final ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        final List<String> heads = Collections.synchronizedList(new ArrayList<String>());
        final Thread thread;
        Upstream(String reply) throws IOException {
            socket.setSoTimeout(3000);
            thread = new Thread(() -> {
                try (Socket client = socket.accept()) {
                    client.setSoTimeout(3000);
                    BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                    StringBuilder head = new StringBuilder();
                    String line;
                    while ((line = in.readLine()) != null && !line.isEmpty()) head.append(line).append('\n');
                    heads.add(head.toString());
                    client.getOutputStream().write(reply.getBytes(StandardCharsets.UTF_8));
                    client.getOutputStream().flush();
                } catch (IOException ignored) { }
            }, "aimlapi-upstream");
            thread.setDaemon(true);
            thread.start();
        }
        String base() { return "http://127.0.0.1:" + socket.getLocalPort(); }
        public void close() throws Exception { socket.close(); thread.join(3000); }
    }

    static String http(int status, String extraHeaders, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return "HTTP/1.1 " + status + " X\r\n" + extraHeaders + "Content-Type: application/json\r\nContent-Length: "
                + bytes.length + "\r\nConnection: close\r\n\r\n" + body;
    }

    static JSONObject shippedEntry() throws Exception {
        Path asset = Files.exists(Paths.get("app/src/main/assets/default_config.json"))
                ? Paths.get("app/src/main/assets/default_config.json") : Paths.get("src/main/assets/default_config.json");
        JSONArray providers = new JSONObject(new String(Files.readAllBytes(asset), StandardCharsets.UTF_8)).getJSONArray("providers");
        int openrouter = -1;
        for (int i = 0; i < providers.length(); i++) {
            JSONObject p = providers.getJSONObject(i);
            if ("openrouter".equals(p.optString("id"))) openrouter = i;
            if ("aimlapi".equals(p.optString("id"))) {
                check(openrouter >= 0 && i == openrouter + 1, "AI/ML API is listed right after OpenRouter");
                return p;
            }
        }
        throw new AssertionError("default_config.json ships an aimlapi provider");
    }

    public static void main(String[] args) throws Exception {
        // 1. Shipped preset: same shape as OpenRouter, no key, exact official host.
        JSONObject entry = shippedEntry();
        check("AI/ML API".equals(entry.getString("name")), "display name");
        check("passthrough".equals(entry.getString("status")) && "openai".equals(entry.getString("protocol")), "openai passthrough");
        check(entry.getBoolean("enabled") && entry.getJSONArray("keys").length() == 0 && !entry.has("accounts"), "ships without credentials");
        URI base = new URI(entry.getString("baseUrl"));
        check("https".equals(base.getScheme()) && HOST.equals(base.getHost()) && base.getPort() == -1
                && "/v1".equals(base.getPath()) && base.getUserInfo() == null && base.getQuery() == null, "exact https://api.aimlapi.com/v1");
        JSONArray models = entry.getJSONArray("models");
        check(models.length() > 0, "preset models");
        for (int i = 0; i < models.length(); i++) check(models.getString(i).contains("/"), "vendor-qualified catalog id " + models.getString(i));

        // 2. Endpoint probe only touches the official host.
        check(ProviderEndpointProbe.supports("aimlapi"), "endpoint probe supports aimlapi");
        check(AccountTransferCodec.PROVIDERS.contains("aimlapi"), "account import/export knows aimlapi");

        // 3. Model sync goes through the standard catalog path.
        JSONObject cfg = VendorPolicyGatewayHttpTest.config(VendorPolicyGatewayHttpTest.provider("aimlapi", "openai", entry.getString("baseUrl"), models.getString(0)));
        GatewayServer gateway = RoutingSetupOfflineTest.server(cfg);
        java.lang.reflect.Method standard = GatewayServer.class.getDeclaredMethod("isStandardProvider", String.class);
        standard.setAccessible(true);
        check((Boolean) standard.invoke(gateway, "aimlapi"), "aimlapi uses the standard /models sync");

        // 4. Catalog: only chat-completions models are kept; key goes to api.aimlapi.com only.
        String catalog = new JSONObject().put("object", "list").put("data", new JSONArray()
                .put(new JSONObject().put("id", "google/gemini-2.5-flash").put("type", "openai/chat-completions"))
                .put(new JSONObject().put("id", "flux/schnell").put("type", "openai/image-generations"))
                .put(new JSONObject().put("id", "text-embedding-3-small").put("type", "openai/embeddings"))
                .put(new JSONObject().put("id", "google/veo-3").put("type", "internal/video-generations/submit"))
                .put(new JSONObject().put("id", "deepseek/deepseek-chat").put("type", "openai/chat-completions"))).toString();
        List<String> requested = Collections.synchronizedList(new ArrayList<String>());
        try (Upstream official = new Upstream(http(200, "", catalog))) {
            List<String> got = StandardModelCatalog.fetch("aimlapi", entry.getString("baseUrl"), KEY, new JSONObject(), url -> {
                requested.add(url);
                URL u = new URL(url);
                check(HOST.equals(u.getHost()) && "https".equals(u.getProtocol()), "catalog request stays on " + HOST + ": " + url);
                return (HttpURLConnection) new URL(official.base() + u.getFile()).openConnection();
            });
            check(Arrays.asList("google/gemini-2.5-flash", "deepseek/deepseek-chat").equals(got), "chat-only catalog: " + got);
            check(Arrays.asList("https://api.aimlapi.com/v1/models").equals(requested), "single catalog request: " + requested);
            check(official.heads.size() == 1 && official.heads.get(0).startsWith("GET /v1/models ")
                    && official.heads.get(0).contains("Authorization: Bearer " + KEY), "bearer key on official catalog request");
        }
        // Other standard providers keep their full catalog (filter is scoped to aimlapi).
        try (Upstream other = new Upstream(http(200, "", catalog))) {
            List<String> got = StandardModelCatalog.fetch("openrouter", "https://openrouter.ai/api/v1", KEY, new JSONObject(),
                    url -> (HttpURLConnection) new URL(other.base() + new URL(url).getFile()).openConnection());
            check(got.size() == 5, "non-aimlapi catalogs are untouched: " + got);
        }

        // 5. A redirect from the official host is not followed, so the key never reaches another host.
        try (Upstream foreign = new Upstream(http(200, "", catalog))) {
            String location = foreign.base() + "/v1/models";
            try (Upstream redirecting = new Upstream(http(302, "Location: " + location + "\r\n", "{}"))) {
                requested.clear();
                List<String> got = StandardModelCatalog.fetch("aimlapi", entry.getString("baseUrl"), KEY, new JSONObject(), url -> {
                    requested.add(url);
                    check(HOST.equals(new URL(url).getHost()), "only the official host is opened: " + url);
                    return (HttpURLConnection) new URL(redirecting.base() + new URL(url).getFile()).openConnection();
                });
                check(got.isEmpty(), "redirected catalog is rejected");
                check(requested.size() == 1, "no follow-up request after redirect: " + requested);
                check(redirecting.heads.size() == 1, "official host saw the request");
                Thread.sleep(200);
                check(foreign.heads.isEmpty(), "redirect target never receives the key");
            }
        }
        System.out.println("AimlApiProviderOfflineTest PASS: " + checks + " checks");
    }
}
