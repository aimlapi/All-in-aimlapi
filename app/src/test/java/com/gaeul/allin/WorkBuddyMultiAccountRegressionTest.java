package com.gaeul.allin;

import com.gaeul.allin.json.*;
import fi.iki.elonen.NanoHTTPD;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Official login dataflow, per-account catalog/refresh and actual local HTTP account rotation. */
public final class WorkBuddyMultiAccountRegressionTest {
    private static int checks;
    private static void check(boolean condition,String label){checks++;if(!condition)throw new AssertionError(label);}
    private static JSONObject oauth(String id,String token,String enterprise,long expires) {
        JSONObject out=MultiAccountGatewayOfflineTest.account(id,"verified-user",token).put("type","oauth")
                .put("domain","copilot.tencent.com").put("expires",expires).put("refreshExpiresAt",System.currentTimeMillis()+86400000);
        if(!enterprise.isEmpty())out.put("enterpriseId",enterprise);return out;
    }
    private static JSONObject provider(String id,JSONArray accounts,String model){return new JSONObject().put("id",id).put("protocol","openai")
            .put("baseUrl",WorkBuddyAuth.origin(id)+"/v2").put("accounts",accounts).put("keys",new JSONArray()).put("models",new JSONArray().put(model));}
    private static JSONObject ask(GatewayServer gateway,String path,Map<String,List<String>> params)throws Exception {
        String inferenceKey = GatewayAccessPolicy.model(path) ? "fixture-inference" : null;
        NanoHTTPD.IHTTPSession base=RoutingSetupOfflineTest.request("127.0.0.1",path,"GET","",inferenceKey);
        NanoHTTPD.IHTTPSession session=(NanoHTTPD.IHTTPSession)java.lang.reflect.Proxy.newProxyInstance(WorkBuddyMultiAccountRegressionTest.class.getClassLoader(),new Class[]{NanoHTTPD.IHTTPSession.class},(p,m,a)->m.getName().equals("getParameters")?params:m.invoke(base,a));
        NanoHTTPD.Response response=gateway.serve(session);
        try{return new JSONObject(ResponsesGatewayOfflineTest.read(response.getData())).put("_http",response.getStatus().getRequestStatus());}
        finally{response.close();}
    }
    private static Map<String,List<String>> query(String... pairs){Map<String,List<String>> result=new HashMap<>();for(int i=0;i<pairs.length;i+=2)result.put(pairs[i],Collections.singletonList(pairs[i+1]));return result;}
    private static final class Official extends HttpURLConnection {
        final FakeApi api;boolean disconnected,seen;final ByteArrayOutputStream sent=new ByteArrayOutputStream();
        Official(String url,FakeApi api)throws Exception{super(new URL(url));this.api=api;}
        public void connect(){throw new AssertionError("Real provider connections are forbidden");}
        public boolean usingProxy(){return false;}public void disconnect(){disconnected=true;}
        public OutputStream getOutputStream(){return sent;}
        public int getResponseCode() throws IOException {
            if (api.identityTimeouts > 0 && getURL().getPath().equals("/v2/plugin/login/account")) {
                api.identityTimeouts--;
                throw new java.net.SocketTimeoutException("synthetic timeout");
            }
            if(!seen){seen=true;api.calls.add(this);}
            return 200;
        }
        public InputStream getInputStream(){return new ByteArrayInputStream(api.answer(this).toString().getBytes(StandardCharsets.UTF_8));}
    }
    private static final class FakeApi {
        int identityTimeouts;
        int states;
        volatile boolean failIdentityAfterDelete;
        final CountDownLatch catalogEntered=new CountDownLatch(1), catalogRelease=new CountDownLatch(1);
        volatile boolean blockInitialCatalog;
        final List<Official> calls=Collections.synchronizedList(new ArrayList<>());
        JSONObject answer(Official connection) {
            String path=connection.getURL().getPath(), q=connection.getURL().getQuery();JSONObject data=new JSONObject();
            if(path.endsWith("/auth/state")){int n=++states;data.put("state","state-"+n).put("authUrl","https://"+connection.getURL().getHost()+"/login?state=state-"+n);}
            else if(path.endsWith("/auth/token")){boolean team=q.contains("state-2");data.put("accessToken",team?"fixture-team":"fixture-personal").put("refreshToken",team?"refresh-team":"refresh-personal").put("expiresIn",3600).put("refreshExpiresIn",86400).put("domain",connection.getURL().getHost()).put("tokenType","Bearer");}
            else if(path.endsWith("/login/account")){
                if(failIdentityAfterDelete && q.contains("state-2"))return new JSONObject().put("code",777);
                boolean team=q.contains("state-2");data.put("uid","verified-user").put("nickname","同名用户").put("type",team?"enterprise":"personal");if(team)data.put("enterpriseId","team-1").put("enterpriseName","测试团队");}
            else if(path.equals("/v3/config")){
                if(blockInitialCatalog && "Bearer fixture-personal".equals(connection.getRequestProperty("Authorization"))) {
                    catalogEntered.countDown();
                    try{if(!catalogRelease.await(12,TimeUnit.SECONDS))throw new AssertionError("catalog release not signalled");}
                    catch(InterruptedException cancelled){Thread.currentThread().interrupt();throw new RuntimeException(cancelled);}
                }
                String own="team-1".equals(connection.getRequestProperty("X-Enterprise-Id"))?"team-only":"personal-only";data.put("agents",new JSONArray().put(new JSONObject().put("name","cli").put("models",new JSONArray().put("shared").put(own))))
                    .put("models",new JSONArray().put(new JSONObject().put("id","shared").put("credits","x1")).put(new JSONObject().put("id",own).put("credits","x2")));
                if ("www.workbuddy.ai".equals(connection.getURL().getHost()))
                    data.getJSONArray("models").put(new JSONObject().put("id","hy-image-3.5"));
            }
            else throw new AssertionError("Unexpected official fixture path: "+path);
            return new JSONObject().put("code",0).put("data",data);
        }
        long count(String path){synchronized(calls){return calls.stream().filter(c->c.getURL().getPath().equals(path)).count();}}
    }
    private static void loginAndCatalog(Path root)throws Exception {
        Path file=root.resolve("login.json");GatewayServer gateway=MultiAccountGatewayOfflineTest.gateway(MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider("workbuddy",new JSONArray(),"shared"))),file);
        FakeApi api=new FakeApi();gateway.setVendorConnectionsForTests(url->{try{return new Official(url,api);}catch(Exception e){throw new IOException(e);}});
        String firstId=null;
        for(int i=1;i<=2;i++) {
            JSONObject init=ask(gateway,"/api/auth/workbuddy/init-login",Collections.emptyMap());check(init.optBoolean("ok"),"Official login initialized");
            check(init.getString("authUrl").contains("version=5.13.1") && init.getString("authUrl").contains("loginSessionId="),"Official platform/version and unique browser session used");
            JSONObject saved=ask(gateway,"/api/auth/workbuddy/poll-login",query("state",init.getString("state")));
            check(saved.optBoolean("ok") && saved.has("id") && !saved.has("token"),"Login returns only a confirmed id, never raw credential");
            if(i==1)firstId=saved.getString("id");else check(!firstId.equals(saved.getString("id")),"Personal and enterprise uid do not overwrite each other");
            long prior=api.count("/v2/plugin/auth/token");JSONObject repeated=ask(gateway,"/api/auth/workbuddy/poll-login",query("state",init.getString("state")));
            check(saved.getString("id").equals(repeated.getString("id")) && api.count("/v2/plugin/auth/token")==prior,"Repeated poll reuses committed outcome without fetching/spending credentials again");
        }
        JSONObject disk=new JSONObject(new String(Files.readAllBytes(file),StandardCharsets.UTF_8));JSONArray accounts=disk.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts");
        check(accounts.length()==2,"Two verified accounts survive serialization/restart");
        for(int i=0;i<2;i++){JSONObject account=accounts.getJSONObject(i);check(account.has("refresh") && account.getLong("expires")>System.currentTimeMillis() && account.getLong("refreshExpiresAt")>account.getLong("expires"),"OAuth refresh and both expiry clocks persisted");check(account.getString("uid").equals("verified-user") && account.getString("domain").equals("copilot.tencent.com"),"Verified uid and domain persisted");}
        awaitCatalog(file,2);
        check(api.count("/v3/config")==2,"Each successful login schedules one catalog call even when polled repeatedly");
        JSONObject current = ask(gateway,"/api/config",Collections.emptyMap()).getJSONArray("providers").getJSONObject(0);
        check(current.getJSONArray("models").toString().equals("[\"shared\",\"personal-only\",\"team-only\"]"),
                "The dashboard receives both account catalogs before any manual sync");
        JSONObject synced=MultiAccountGatewayOfflineTest.post(gateway,"/api/auth/workbuddy/sync-models",new JSONObject());check(synced.optBoolean("ok"),"Scoped model catalog synchronizes");
        accounts=MultiAccountGatewayOfflineTest.live(gateway).getJSONArray("providers").getJSONObject(0).getJSONArray("accounts");
        check(accounts.getJSONObject(0).getJSONArray("models").toString().contains("personal-only") && !accounts.getJSONObject(0).getJSONArray("models").toString().contains("team-only"),"Personal model cache remains personal");
        check(accounts.getJSONObject(1).getJSONArray("models").toString().contains("team-only") && !accounts.getJSONObject(1).getJSONArray("models").toString().contains("personal-only"),"Enterprise model cache remains enterprise");
        for(Official call:new ArrayList<>(api.calls))if(call.getURL().getPath().equals("/v3/config")) {
            boolean team="Bearer fixture-team".equals(call.getRequestProperty("Authorization"));
            check(team?"team-1".equals(call.getRequestProperty("X-Enterprise-Id")) && "team-1".equals(call.getRequestProperty("X-Tenant-Id")):call.getRequestProperty("X-Enterprise-Id")==null && call.getRequestProperty("X-Tenant-Id")==null,"Actual catalog transport has exactly the selected enterprise scope");
            check(call.disconnected && !call.getInstanceFollowRedirects(),"Catalog credentials cannot follow a redirect");
        }
        int before=api.calls.size();JSONObject rejected=ask(gateway,"/api/auth/workbuddy/poll-login",query("state","state-1","baseUrl","https://attacker.invalid"));
        check(rejected.getInt("_http")==400 && api.calls.size()==before,"Untrusted login origin rejected before transport");
        String redacted=ask(gateway,"/api/config",Collections.emptyMap()).toString();
        check(!redacted.contains("fixture-personal") && !redacted.contains("refresh-personal") && !redacted.contains("refresh-team"),"Configuration view redacts saved OAuth tokens");
    }
    private static JSONArray diskAccounts(Path file)throws Exception {
        return new JSONObject(new String(Files.readAllBytes(file),StandardCharsets.UTF_8)).getJSONArray("providers").getJSONObject(0).getJSONArray("accounts");
    }
    private static void awaitCatalog(Path file,int expected)throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
        do {
            int n=0;JSONArray accounts=diskAccounts(file);
            for(int i=0;i<accounts.length();i++)if(accounts.getJSONObject(i).has("models"))n++;
            if(n==expected)return;
            Thread.sleep(25);
        }while(System.nanoTime()<deadline);
        throw new AssertionError("background model catalog not persisted");
    }
    private static void deletedIdentityCanRejoin(Path root)throws Exception {
        Path file=root.resolve("relogin.json");
        GatewayServer gateway=MultiAccountGatewayOfflineTest.gateway(MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider("workbuddy",new JSONArray(),"shared"))),file);
        FakeApi api=new FakeApi();api.blockInitialCatalog=true;api.failIdentityAfterDelete=true;
        gateway.setVendorConnectionsForTests(url->{try{return new Official(url,api);}catch(Exception e){throw new IOException(e);}});
        ExecutorService client=Executors.newSingleThreadExecutor();
        try {
            String poll="/api/auth/workbuddy/poll-login";
            Map<String,List<String>> empty=Collections.emptyMap();
            String first=ask(gateway,"/api/auth/workbuddy/init-login",empty).getString("state");
            Future<JSONObject> login=client.submit(()->ask(gateway,poll,query("state",first)));
            check(api.catalogEntered.await(4,TimeUnit.SECONDS),"catalog is genuinely waiting upstream");
            String old=login.get(2,TimeUnit.SECONDS).getString("id");
            check(diskAccounts(file).length()==1,"durable login response while optional catalog is blocked");
            String expected=ask(gateway,"/api/config",empty).getJSONObject("providerStateTokens").getString("workbuddy");
            JSONObject removed=MultiAccountGatewayOfflineTest.post(gateway,"/api/auth/workbuddy/remove",new JSONObject().put("id",old).put("expectedStateToken",expected));
            check(removed.optBoolean("removed") && diskAccounts(file).length()==0,"remove prior instance from the durable pool");
            long calls=api.count("/v2/plugin/auth/token");
            check(ask(gateway,poll,query("state",first)).getInt("_http")==409 && api.count("/v2/plugin/auth/token")==calls,"old completed flow cannot reinsert a removed account");
            String failed=ask(gateway,"/api/auth/workbuddy/init-login",empty).getString("state");
            check(ask(gateway,poll,query("state",failed)).getInt("_http")==502,"terminal official identity failure is not a save retry");
            check(ask(gateway,poll,query("state",failed)).getInt("_http")==410 && diskAccounts(file).length()==0,"failed authorization not reused or published");
            String fresh=ask(gateway,"/api/auth/workbuddy/init-login",empty).getString("state");
            GatewayServer.setConfigWriteHookForTests(()->{throw new IllegalStateException("fixture disk failure");});
            try {check("save-failed".equals(ask(gateway,poll,query("state",fresh)).optString("status")) && diskAccounts(file).length()==0,"confirmed identity, failed save never claims success");}
            finally{GatewayServer.setConfigWriteHookForTests(null);}
            calls=api.count("/v2/plugin/auth/token");long identities=api.count("/v2/plugin/login/account");
            String restored=ask(gateway,poll,query("state",fresh)).getString("id");
            check(api.count("/v2/plugin/auth/token")==calls && api.count("/v2/plugin/login/account")==identities,"save retry does not repeat official token or identity requests");
            JSONArray saved=diskAccounts(file);
            check(saved.length()==1 && !old.equals(restored) && restored.equals(saved.getJSONObject(0).optString("id"))
                   && "verified-user".equals(saved.getJSONObject(0).optString("uid")),"same verified identity joins again as one new durable slot");
            api.catalogRelease.countDown();awaitCatalog(file,1);
            check(restored.equals(diskAccounts(file).getJSONObject(0).getString("id")),"late catalog cannot revive removed slot");
        }finally{api.catalogRelease.countDown();client.shutdownNow();gateway.stop();}
    }
    private static JSONObject ensure(GatewayServer gateway,JSONObject account)throws Exception {
        return (JSONObject)MultiAccountGatewayOfflineTest.invoke(gateway,"ensureStoredToken",new Class[]{String.class,JSONObject.class,String.class},"workbuddy",account,null);
    }
    private static void refresh(Path root)throws Exception {
        JSONObject expired=oauth("refresh-A","old-access","team-1",System.currentTimeMillis()-1);
        JSONObject other=oauth("refresh-B","other-access","other-team",System.currentTimeMillis()+3600000);
        Path file=root.resolve("refresh.json");GatewayServer gateway=MultiAccountGatewayOfflineTest.gateway(MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider("workbuddy",new JSONArray().put(expired).put(other),"shared"))),file);
        AtomicInteger calls=new AtomicInteger();gateway.setTokenRefreshForTests((snapshot,force)->WorkBuddyAuth.refreshCandidate("workbuddy",snapshot,(id,account)->{
            calls.incrementAndGet();Thread.sleep(30);return new JSONObject().put("accessToken","new-access").put("refreshToken","new-refresh").put("expiresIn",3600).put("refreshExpiresIn",86400);
        }));
        ExecutorService workers=Executors.newFixedThreadPool(4);
        try {List<Future<JSONObject>> answers=new ArrayList<>();for(int i=0;i<4;i++)answers.add(workers.submit(()->ensure(gateway,expired)));
            for(Future<JSONObject> answer:answers){JSONObject result=answer.get(10,TimeUnit.SECONDS);check(result.getString("token").equals("new-access") && result.getString("enterpriseId").equals("team-1"),"Concurrent refresh retains enterprise identity");}
        }finally{workers.shutdownNow();check(workers.awaitTermination(5,TimeUnit.SECONDS),"Refresh workers stopped");}
        check(calls.get()==1,"Expired account refreshed exactly once across concurrent callers");
        JSONArray persisted=new JSONObject(new String(Files.readAllBytes(file),StandardCharsets.UTF_8)).getJSONArray("providers").getJSONObject(0).getJSONArray("accounts");
        check("new-refresh".equals(persisted.getJSONObject(0).getString("refresh")) && "other-access".equals(persisted.getJSONObject(1).getString("token")),"Refresh persists only its own account");
        JSONObject staticKey=oauth("static","static-key","",1).put("type","api");ensure(gateway,staticKey);check(calls.get()==1,"Static API key never refreshes");
        // 方案 B：
        // 1) saveFailure=true：上游已返回新凭据但写盘瞬时失败 -> 旧 refresh 永久记 SPENT(s)，新凭据留在 pendingRotation 内存队列，
        //    磁盘恢复可写后第二次调用直接补落盘（零上游重放，spent.get()==1），不再丢票毁号；
        // 2) saveFailure=false：发包后未知断流写 u -> 允许最多 1 次受控恢复试探（spent.get()==2），二次未知失败永久升级为 SPENT(s)，
        //    第 3 次调用严格阻断（spent.get() 仍为 2）。
        {
            Path path = root.resolve("write-fail.json");
            JSONObject lost = oauth("lost-true", "lost-access", "", 1);
            GatewayServer blocked = MultiAccountGatewayOfflineTest.gateway(MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider("workbuddy", new JSONArray().put(lost), "shared"))), path);
            AtomicInteger spent = new AtomicInteger();
            blocked.setTokenRefreshForTests((snapshot, force) -> {
                spent.incrementAndGet();
                ResponsesGatewayOfflineTest.set(blocked, "configFile", root.resolve("missing/config.json").toFile());
                return WorkBuddyAuth.merge(snapshot, new JSONObject().put("accessToken", "uncommitted").put("refreshToken", "spent-new").put("expiresIn", 3600));
            });
            try {
                try { ensure(blocked, lost); throw new AssertionError("Unwritable disk refresh must fail first"); }
                catch (IOException expected) { checks++; }
                finally { ResponsesGatewayOfflineTest.set(blocked, "configFile", path.toFile()); }
                check(new JSONObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)).getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).getString("token").equals("lost-access"), "Uncommitted credential not yet on disk");
                JSONObject recovered = ensure(blocked, lost);
                check(spent.get() == 1, "Pending rotation commits without replaying spent refresh: " + spent.get());
                check("uncommitted".equals(recovered.getString("token")) && "spent-new".equals(recovered.getString("refresh")), "Pending rotation rescued rotated credentials");
                check("uncommitted".equals(new JSONObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)).getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).getString("token")), "Rescued credential persisted once disk recovered");
            } finally { blocked.stop(); }
        }
        {
            Path path = root.resolve("unknown.json");
            JSONObject lost = oauth("lost-false", "lost-access", "", 1);
            GatewayServer blocked = MultiAccountGatewayOfflineTest.gateway(MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider("workbuddy", new JSONArray().put(lost), "shared"))), path);
            AtomicInteger spent = new AtomicInteger();
            blocked.setTokenRefreshForTests((snapshot, force) -> {
                spent.incrementAndGet();
                throw new WorkBuddyAuth.Failure("result unknown", false, 0);
            });
            try {
                for (int i = 0; i < 3; i++) {
                    try { ensure(blocked, lost); throw new AssertionError("Unknown refresh succeeded"); }
                    catch (IOException expected) { checks++; }
                }
                check(spent.get() == 2, "Plan B allows at most 1 controlled recovery probe for u fence, then locks as SPENT: " + spent.get());
                check(new JSONObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)).getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).getString("token").equals("lost-access"), "Failed credential never mutates disk");
            } finally { blocked.stop(); }
        }
    }
    private static void headersAndHttp()throws Exception {
        JSONObject enterprise=oauth("team","fixture-A","team-1",System.currentTimeMillis()+3600000);
        for(String provider:new String[]{"workbuddy","workbuddy-ai"}) {
            String url=WorkBuddyAuth.origin(provider)+"/v2/chat/completions";
            Map<String,String> head=WorkBuddyPolicy.headers(provider,url,"fixture-A",enterprise,"session","request");
            check("team-1".equals(head.get("X-Enterprise-Id")) && "team-1".equals(head.get("X-Tenant-Id")),"Both sites carry paired enterprise headers");
            check(WorkBuddyPolicy.headers(provider,"https://attacker.invalid/v2/chat/completions","fixture-A",enterprise,"session","request").isEmpty(),"Untrusted chat origin gets no credentials or identity");
            for(String invalid:new String[]{"\r\n","team\r\nInjected: yes","\u0001"}) {
                JSONObject bad=new JSONObject(enterprise.toString()).put("enterpriseId",invalid);
                try{WorkBuddyPolicy.headers(provider,url,"fixture-A",bad,"session","request");throw new AssertionError("Invalid identity accepted");}catch(IllegalArgumentException expected){checks++;}
            }
            JSONArray accounts=new JSONArray().put(enterprise).put(oauth("personal","fixture-B","",System.currentTimeMillis()+3600000));
            JSONObject p=provider(provider,accounts,"model");JSONObject cfg=VendorPolicyGatewayHttpTest.config(p);
            try(VendorPolicyGatewayHttpTest.Upstream upstream=new VendorPolicyGatewayHttpTest.Upstream((r,n)->new VendorPolicyGatewayHttpTest.Reply(200,"text/event-stream",DeepSeekHarnessGatewayHttpTest.sse()));VendorPolicyGatewayHttpTest.Gateway gateway=new VendorPolicyGatewayHttpTest.Gateway(cfg,upstream,false)) {
                for(int i=0;i<4;i++)check(VendorPolicyGatewayHttpTest.post(gateway,"/v1/chat/completions",VendorPolicyGatewayHttpTest.body(provider+"/model",i%2==0),"session-"+i).status==200,"Actual local HTTP account request succeeds");
                check(upstream.requests.size()==4,"Exactly one physical send per normal request");
                for(int i=0;i<4;i++){Map<String,String> sent=upstream.requests.get(i).headers;check((i%2==0?"Bearer fixture-A":"Bearer fixture-B").equals(sent.get("Authorization")),"Actual outgoing credentials rotate, not just UI rows");check(i%2==0?"team-1".equals(sent.get("X-Enterprise-Id")) && "team-1".equals(sent.get("X-Tenant-Id")):sent.get("X-Enterprise-Id")==null && sent.get("X-Tenant-Id")==null,"No enterprise identity crosses accounts");}
                check(VendorPolicyGatewayHttpTest.post(gateway,"/v1/chat/completions",VendorPolicyGatewayHttpTest.body(provider+"/model",false),"session-3").status==200 && upstream.requests.size()==5,"Existing conversation continues successfully");
                check("Bearer fixture-B".equals(upstream.requests.get(4).headers.get("Authorization")),"Same conversation retains the prior account instead of rotating");
            }
        }
        JSONObject cfg=VendorPolicyGatewayHttpTest.config(provider("workbuddy",new JSONArray().put(enterprise).put(oauth("spare","fixture-B","",System.currentTimeMillis()+3600000)),"model"));
        cfg.getJSONObject("failover").put("maxTargets",1);
        try(VendorPolicyGatewayHttpTest.Upstream upstream=new VendorPolicyGatewayHttpTest.Upstream((r,n)->"Bearer fixture-A".equals(r.headers.get("Authorization"))?new VendorPolicyGatewayHttpTest.Reply(429,"application/json","{\"error\":{\"type\":\"rate_limit_error\",\"code\":\"rate_limit_error\",\"message\":\"rate limit\"}}") :new VendorPolicyGatewayHttpTest.Reply(200,"text/event-stream",DeepSeekHarnessGatewayHttpTest.sse()));VendorPolicyGatewayHttpTest.Gateway gateway=new VendorPolicyGatewayHttpTest.Gateway(cfg,upstream,false)) {
            VendorPolicyGatewayHttpTest.Result fallback=VendorPolicyGatewayHttpTest.post(gateway,"/v1/chat/completions",VendorPolicyGatewayHttpTest.body("workbuddy/model",false));
            check(fallback.status==200,"A clear quota failure safely tries the other account; status="+fallback.status+" sends="+upstream.requests.size()+" body="+fallback.body);
            check(upstream.requests.size()==2,"Account fallback does not consume a second provider/model target budget");
            check(VendorPolicyGatewayHttpTest.post(gateway,"/v1/chat/completions",VendorPolicyGatewayHttpTest.body("workbuddy/model",false)).status==200 && upstream.requests.size()==3,"Quota cooldown does not block the healthy account");
        }
        try(VendorPolicyGatewayHttpTest.Upstream upstream=new VendorPolicyGatewayHttpTest.Upstream((r,n)->new VendorPolicyGatewayHttpTest.Reply(429,"application/json","{\"error\":{\"message\":\"quota\"}}"));VendorPolicyGatewayHttpTest.Gateway gateway=new VendorPolicyGatewayHttpTest.Gateway(new JSONObject(cfg.toString()),upstream,false)) {
            check(VendorPolicyGatewayHttpTest.post(gateway,"/v1/chat/completions",VendorPolicyGatewayHttpTest.body("workbuddy/model",false)).status==429 && upstream.requests.size()==1,"Ambiguous 429 without a structured rejection is not replayed on another account");
        }
        JSONObject nativeProvider=provider("workbuddy",new JSONArray().put(enterprise),"claude-opus-5.5");
        try(VendorPolicyGatewayHttpTest.Upstream upstream=new VendorPolicyGatewayHttpTest.Upstream((r,n)->new VendorPolicyGatewayHttpTest.Reply(200,"text/event-stream",WorkBuddyNativeGatewayHttpTest.BASE));VendorPolicyGatewayHttpTest.Gateway gateway=new VendorPolicyGatewayHttpTest.Gateway(VendorPolicyGatewayHttpTest.config(nativeProvider),upstream,false)) {
            check(VendorPolicyGatewayHttpTest.post(gateway,"/v1/messages",VendorPolicyGatewayHttpTest.body("workbuddy/claude-opus-5.5",false)).status==200,"Native Messages aggregation works");
            check(upstream.requests.size()==1 && "/v1/messages".equals(upstream.requests.get(0).path) && "team-1".equals(upstream.requests.get(0).headers.get("X-Enterprise-Id")) && "team-1".equals(upstream.requests.get(0).headers.get("X-Tenant-Id")),"Actual native transport carries selected enterprise identity");
        }
    }
    private static void internationalLogin(Path root) throws Exception {
        Path file = root.resolve("login-global.json");
        JSONObject cfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                .put(provider("workbuddy", new JSONArray(), "shared"))
                .put(provider("workbuddy-ai", new JSONArray(), "shared")));
        GatewayServer gateway = MultiAccountGatewayOfflineTest.gateway(cfg, file);
        FakeApi api = new FakeApi();
        gateway.setVendorConnectionsForTests(url -> {
            try {
                Official request = new Official(url, api);
                if (!"www.workbuddy.ai".equals(request.getURL().getHost())) throw new AssertionError("Global sign-in must stay on the global API");
                return request;
            } catch (Exception failure) {
                throw new IOException(failure);
            }
        });
        String initPath = "/api/auth/workbuddy-ai/init-login";
        String pollPath = "/api/auth/workbuddy-ai/poll-login";
        JSONObject init = ask(gateway, initPath, Collections.emptyMap());
        check(init.optBoolean("ok") && "https://www.workbuddy.ai".equals(init.optString("baseUrl")),
                "Android international login starts on the international gateway route");
        check("platform=workbuddy-ai".equals(api.calls.get(0).getURL().getQuery()),
                "International browser authorization uses the international platform");
        Map<String, List<String>> state = query("state", init.getString("state"));
        api.identityTimeouts = 2;
        for (int i=0; i<2; i++) {
            JSONObject pending = ask(gateway, pollPath, state);
            check("pending".equals(pending.optString("status")) && "identity".equals(pending.optString("phase")),
                    "A transient identity timeout keeps the original flow");
        }
        JSONObject saved = ask(gateway, pollPath, state);
        check(saved.optBoolean("ok") && "success".equals(saved.optString("status")) && saved.has("id"),
                "International account login returns a confirmed saved slot");
        JSONObject repeated = ask(gateway, pollPath, state);
        check(saved.getString("id").equals(repeated.optString("id"))
                && api.count("/v2/plugin/auth/token") == 1 && api.count("/v2/plugin/login/account") == 1,
                "Repeat confirmation neither exchanges credentials nor creates another account");
        JSONArray rows = new JSONObject(Files.readString(file, StandardCharsets.UTF_8)).getJSONArray("providers");
        check(rows.getJSONObject(0).getJSONArray("accounts").length() == 0
                && rows.getJSONObject(1).getJSONArray("accounts").length() == 1,
                "International login persists exactly one account in the international pool only");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        JSONObject global;
        do {
            global = new JSONObject(Files.readString(file, StandardCharsets.UTF_8)).getJSONArray("providers").getJSONObject(1);
            if (global.getJSONArray("models").length() == 2) break;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        check(global.getJSONArray("models").toString().equals("[\"shared\",\"personal-only\"]")
                && global.getJSONObject("modelMeta").has("personal-only")
                && global.optBoolean("accessAccountCatalogScoped")
                && GatewayAccessCatalog.poolFingerprint(global).equals(global.optString("accessCatalogPool")),
                "International login publishes durable models, metadata and pool scope without manual sync");
        check(global.getJSONArray("imageModels").toString().equals("[\"hy-image-3.5\"]")
                && global.getJSONArray("accounts").getJSONObject(0).getJSONArray("imageModels").toString().equals("[\"hy-image-3.5\"]"),
                "Image catalog is published alongside text without another upstream request");
        check(api.count("/v3/config") == 1, "International login and its repeated poll fetch the catalog once");
        JSONObject published = ask(gateway, "/v1/models", Collections.emptyMap());
        check(published.getInt("_http") == 200 && published.getJSONArray("data").toString().contains("workbuddy-ai/personal-only"),
                "The newly discovered international model is exposed to clients automatically");
        JSONObject desktop = ask(gateway, "/api/auth/workbuddy/init-login", query("region", "global"));
        check(desktop.optBoolean("ok") && "https://www.workbuddy.ai".equals(desktop.optString("baseUrl")),
                "Desktop global region resolves to the same international API");
        Map<String,List<String>> expired = query("state", desktop.getString("state"));
        api.identityTimeouts = 3;
        for (int status : new int[]{200,200,502,410}) {
            check(ask(gateway,pollPath,expired).getInt("_http")==status,"Bounded retries must retire a failed flow");
        }
    }

    public static void main(String[] args)throws Exception {
        Path root=Files.createTempDirectory("workbuddy-multi-regression-");
        try {loginAndCatalog(root);internationalLogin(root);deletedIdentityCanRejoin(root);refresh(root);headersAndHttp();check(IngressMemoryBudget.usedBytes()==0,"HTTP resources and body budgets released");System.out.println("WorkBuddyMultiAccountRegressionTest PASS checks="+checks);}
        finally{NetworkPolicy.configure(null);MultiAccountGatewayOfflineTest.clean(root);}
    }
}
