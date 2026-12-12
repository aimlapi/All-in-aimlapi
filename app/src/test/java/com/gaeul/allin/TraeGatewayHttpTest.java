package com.gaeul.allin;

import fi.iki.elonen.NanoHTTPD;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.gaeul.allin.json.*;

/** Real loopback HTTP on both sides of the gateway; credentials and upstream are synthetic. */
public final class TraeGatewayHttpTest {
    static final String TOKEN="synthetic-trae-token", AUTH="fixture-auth";
    static final String END="event: token_usage\ndata: {\"input_tokens\":4,\"output_tokens\":2}\n\nevent: done\ndata: {}\n\n";
    static void check(boolean b,String msg) { if(!b) throw new AssertionError(msg); }
    static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static final class Upstream implements AutoCloseable {
        final ServerSocket server; final Thread thread; final AtomicInteger count=new AtomicInteger();
        /** Answers this fixture saw the gateway close while it was still writing them. */
        final AtomicInteger closedByGateway=new AtomicInteger();
        volatile String mode="ok", body="", path=""; volatile Throwable failure;
        volatile CountDownLatch wrote=new CountDownLatch(1), release=new CountDownLatch(1);
        volatile int failFirst=0;
        private synchronized boolean failing() { if(failFirst>0){failFirst--;return true;} return false; }
        final java.util.List<String> seen=java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        final java.util.List<String> seenHeaders=java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        Upstream() throws Exception {
            server=new ServerSocket(0,16,InetAddress.getByName("127.0.0.1"));
            thread=new Thread(()->{while(!server.isClosed()) try { final Socket s=server.accept(); new Thread(()->handle(s)).start(); } catch(IOException e) {if(!server.isClosed()) failure=e;} });
            thread.setDaemon(true); thread.start();
        }
        void handle(Socket s) {
            try(Socket c=s) {
                c.setSoTimeout(10000); InputStream in=c.getInputStream(); ByteArrayOutputStream h=new ByteArrayOutputStream(); int state=0,x;
                while(state<4 && (x=in.read())!=-1) {h.write(x); state=state==0&&x==13?1:state==1&&x==10?2:state==2&&x==13?3:state==3&&x==10?4:0; if(h.size()>65536)throw new IOException("headers");}
                String header=h.toString("UTF-8"); path=header.split(" ")[1]; int len=0;
                for(String line:header.split("\r\n")) if(line.toLowerCase(Locale.ROOT).startsWith("content-length:"))len=Integer.parseInt(line.substring(15).trim());
                byte[] data=new byte[len]; int pos=0,n; while(pos<len && (n=in.read(data,pos,len-pos))!=-1)pos+=n; if(pos!=len)throw new EOFException();
                body=new String(data,StandardCharsets.UTF_8); int index=count.incrementAndGet(); seen.add(body); seenHeaders.add(header); String m=mode;
                if(path.equals("/api/ide/v1/batch_get_detail_param")) {
                    boolean ide=header.toLowerCase(Locale.ROOT).contains("x-app-version: 3.4.30");
                    int status=ide&&m.equals("catalog-ide-failed")?401:200;
                    byte[] dataOut=status==401?bytes("{\"code\":1001}"):largeCatalog(ide);
                    OutputStream out=c.getOutputStream();
                    out.write(bytes("HTTP/1.1 "+status+" Fixture\r\nContent-Type: application/json\r\n"+(status==200?"Content-Encoding: gzip\r\n":"")+"Content-Length: "+dataOut.length+"\r\nConnection: close\r\n\r\n"));
                    out.write(dataOut);
                    return;
                }
                boolean failing=failing(), wrong=m.equals("wrong4001")||m.equals("wrong4008")||m.equals("mixed1005_4001"), sseWrong=m.equals("sse4001")||m.equals("sse1005")||m.equals("sseusage4001");
                // A failure the plugin reads by the code Trae named rather than by the status that carried
                // it: jw = the answer asks another candidate, jn = it is final. The status is in the name.
                int named=0; Integer namedStatus=null;
                if(m.startsWith("jw")||m.startsWith("jn")) {
                    String[] pieces=m.split("_");
                    namedStatus=Integer.valueOf(Integer.parseInt(pieces[0].substring(2)));
                    named="quota".equals(pieces[1])?0:Integer.parseInt(pieces[1]);
                }
                boolean namedReply=namedStatus!=null && (m.startsWith("jn") || failing);
                boolean answered=m.startsWith("jw") && !failing;
                int status=namedReply?namedStatus.intValue():wrong&&failing?400:m.equals("401")?401:m.equals("400")?400:200;
                boolean json=namedReply||(wrong&&failing)||m.equals("json")||status!=200;
                String text=namedReply?(named>0?"{\"error\":{\"code\":"+named+",\"message\":\"synthetic function\"}}":"{\"error\":{\"message\":\"quota exceeded\"}}")
                        :wrong&&failing?"{\"error\":{\"code\":"+(m.equals("wrong4001")?4001:m.equals("mixed1005_4001")?(failFirst==0?4001:1005):4008)+",\"message\":\"synthetic function\"}}"
                        :m.equals("sseusage4001")?(failing?"event: token_usage\ndata: {\"input_tokens\":111,\"output_tokens\":7}\n\nevent: error\ndata: {\"code\":4001,\"message\":\"synthetic function\"}\n\n":"event: output\ndata: {\"content\":\"hello\"}\n\nevent: done\ndata: {}\n\n")
                        :sseWrong&&failing?"event: error\ndata: {\"code\":"+(m.equals("sse4001")?4001:1005)+",\"message\":\"synthetic function\"}\n\n"
                        :m.equals("late4001")?"event: output\ndata: {\"content\":\"partial\"}\n\nevent: error\ndata: {\"code\":4001,\"message\":\"synthetic function\"}\n\n"
                        :m.equals("rate")?"event: error\ndata: {\"code\":4011,\"message\":\"requests have exceeded the rate limit\"}\n\nevent: done\ndata: {}\n\n"
                        :json?"{\"error\":{\"message\":\"synthetic failure\"}}"
                        :m.equals("truncated")?"event: output\ndata: {\"content\":\"partial\"}\n\n"
                        :m.equals("error")?"event: output\ndata: {\"content\":\"partial\"}\n\nevent: error\ndata: {\"code\":1}\n\n"
                        :m.equals("tool")?"event: output\ndata: {\"tool_calls\":[{\"id\":\"call_fixture_123\",\"function\":{\"name\":\"run\",\"arguments\":\"{}\"}}]}\n\n"+END
                        :"event: output\ndata: {\"content\":\"hello\"}\n\n";
                if (m.equals("tool-thinking") || m.equals("thinking-only")) {
                    text = "event: output\ndata: {\"reasoning_content\":\"qa-unsigned-thought\"}\n\n";
                    if (m.equals("tool-thinking")) text += "event: output\ndata: {\"tool_calls\":[{\"id\":\"call_qa_replay\",\"function\":{\"name\":\"run\",\"arguments\":\"{\\\"number\\\":7}\"}}]}\n\n";
                    text += END;
                }
                if (m.startsWith("format-")) {
                    String content = m.startsWith("format-bad") ? "{\"id\":7}" : m.equals("format-prose") ? "not JSON"
                            : m.equals("format-length") ? "{\"id\":" : "```json\n{\"id\":\"work-12\",\"note\":\"<tool_call>literal</tool_call>\"}\n```";
                    String finish = m.equals("format-length") ? "length" : "stop";
                    text = "event: output\ndata: " + new JSONObject().put("content", content) + "\n\n"
                            + "event: done\ndata: " + new JSONObject().put("finish_reason", finish) + "\n\n";
                    if (m.equals("format-bad-after-reasoning")) {
                        text = "event: output\ndata: " + new JSONObject().put("reasoning_content", "checking format") + "\n\n" + text;
                    }
                }
                OutputStream out=c.getOutputStream(); out.write(bytes("HTTP/1.1 "+status+" Fixture\r\nContent-Type: "+(json?"application/json":"text/event-stream")+"\r\nConnection: close\r\n\r\n"));out.write(bytes(text));out.flush();wrote.countDown();
                if(m.equals("hold")) {release.await(10,TimeUnit.SECONDS); try {out.write(bytes(END));out.flush();}catch(IOException disconnected) {}}
                else if(m.equals("cancel")) {
                    // The answer keeps arriving until the client's own cancellation closes this socket.
                    release.await(15,TimeUnit.SECONDS);
                    try { for(int i=0;i<400;i++){out.write(bytes("event: output\ndata: {\"content\":\"drip\"}\n\n"));out.flush();Thread.sleep(10);} }
                    catch(IOException gatewayClosed) { }
                    boolean closed=false;
                    try { c.setSoTimeout(5000); while(in.read()!=-1) { } closed=true; }
                    catch(SocketTimeoutException stillOpen) { }
                    catch(IOException reset) { closed=true; }
                    if(closed) closedByGateway.incrementAndGet();
                }
                else if(m.equals("ok")||answered||((wrong||sseWrong)&&!failing&&!m.equals("sseusage4001"))) {out.write(bytes(END));out.flush();}
            } catch(Throwable e) {if(!server.isClosed())failure=e;}
        }
        public void close() throws Exception { release.countDown(); server.close();thread.join(3000);if(failure!=null)throw new AssertionError("upstream fixture",failure); }
    }
    static final class Gateway extends NanoHTTPD implements AutoCloseable {
        final GatewayServer inner;
        Gateway(JSONObject config,Path dir,Upstream upstream) throws Exception {
            super("127.0.0.1",0);inner=RoutingSetupOfflineTest.server(config);
            ResponsesGatewayOfflineTest.set(inner,"configFile",dir.resolve("config.json").toFile());
            ResponsesGatewayOfflineTest.set(inner,"groupTurns",new ConcurrentHashMap<String,Integer>());
            Files.write(dir.resolve("config.json"),bytes(config.toString()));
            inner.setTraeOriginForTests("http://127.0.0.1:"+upstream.server.getLocalPort());start(NanoHTTPD.SOCKET_READ_TIMEOUT,true);
        }
        public Response serve(IHTTPSession s){return inner.serve(s);}
        protected boolean useGzipWhenAccepted(Response r){return inner.useGzipWhenAccepted(r);}
        public void close(){stop();inner.retireForRestore();}
    }
    static JSONObject config(Upstream fallback) throws Exception {
        JSONObject meta=new JSONObject().put("function","chat_v3").put("modelName","fixture__dev").put("multimodal",true).put("maxOutput",4096).put("levels",new JSONArray("[\"light\",\"high\"]"));
        JSONObject modelMeta=new JSONObject().put("fixture",meta);
        JSONObject account=TraeDevice.create().put("id","account-fixture").put("generation","generation-fixture").put("token",TOKEN).put("refresh","synthetic-refresh").put("expires",System.currentTimeMillis()+86400000L).put("uid","fixture-uid").put("name","fixture").put("enabled",true).put("models",new JSONArray().put("fixture")).put("modelMeta",modelMeta);
        JSONObject trae=new JSONObject().put("id","trae-cn").put("status","ported").put("protocol","trae").put("enabled",true).put("baseUrl","http://evil.invalid").put("keys",new JSONArray().put(TOKEN)).put("models",new JSONArray().put("fixture")).put("modelMeta",modelMeta).put("accounts",new JSONArray().put(account));
        JSONObject backup=new JSONObject().put("id","backup").put("protocol","openai").put("enabled",true).put("baseUrl","http://127.0.0.1:"+fallback.server.getLocalPort()+"/v1").put("keys",new JSONArray().put("synthetic-backup")).put("models",new JSONArray().put("fixture"));
        return new JSONObject().put("server",new JSONObject().put("authKey",AUTH)).put("setup",new JSONObject().put("done",true)).put("privacy",new JSONObject().put("enabled",false)).put("routing",new JSONObject().put("groupsEnabled",true)).put("failover",new JSONObject().put("enabled",true).put("maxTargets",2).put("maxAttempts",4)).put("providers",new JSONArray().put(trae).put(backup)).put("groups",new JSONArray().put(new JSONObject().put("id","fixture").put("strategy","order").put("targets",new JSONArray().put("trae-cn/fixture").put("backup/fixture"))));
    }
    static JSONObject chat(String model,boolean stream) {return new JSONObject().put("model",model).put("stream",stream).put("messages",new JSONArray().put(new JSONObject().put("role","user").put("content","hello")));}

    static JSONObject catalog(boolean ide) {
        JSONObject shared=new JSONObject().put("config_name","fixture").put("model_detail_list",new JSONArray()
                .put(new JSONObject().put("model_name",ide?"wrong__dev":"fixture__dev")));
        JSONObject hiddenShared=new JSONObject().put("config_name","hidden-shared").put("is_invisible_to_user",!ide);
        JSONArray rows=new JSONArray().put(shared).put(hiddenShared);
        if(ide) {
            rows.put(new JSONObject().put("config_name","hidden-ide").put("is_invisible_to_user",true));
            rows.put(new JSONObject().put("config_name","ide-only").put("model_detail_list",new JSONArray()
                    .put(new JSONObject().put("model_name","ide-only__dev")).put(new JSONObject().put("model_name","ide-only__max")))
                    .put("context_window_tokens",new JSONObject().put("dev",100).put("max",200)));
        }
        return new JSONObject().put("function_configs",new JSONArray().put(new JSONObject()
                .put("function",ide?"solo_agent":"chat_v3").put("config_info_list",rows)));
    }

    static byte[] largeCatalog(boolean ide) throws IOException {
        byte[] catalog=bytes(catalog(ide).put("prompt_fixture","p".repeat(2*1024*1024+1024)).toString());
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(java.util.zip.GZIPOutputStream gzip=new java.util.zip.GZIPOutputStream(out)) { gzip.write(catalog); }
        return out.toByteArray();
    }
    static final class Result {int status;String body;}
    static Result http(Gateway g,String path,String method,JSONObject body,boolean auth) throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+g.getListeningPort()+path).openConnection(); c.setConnectTimeout(5000);c.setReadTimeout(10000);c.setRequestMethod(method);c.setRequestProperty("Accept-Encoding","identity");if(auth)c.setRequestProperty("Authorization","Bearer "+(path.startsWith("/api/")?GatewayManagementCredential.get():AUTH));
        if(body!=null){c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json");try(OutputStream o=c.getOutputStream()){o.write(bytes(body.toString()));}}
        Result r=new Result();r.status=c.getResponseCode();InputStream in=r.status>=400?c.getErrorStream():c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream();if(in!=null)try(InputStream i=in){byte[] b=new byte[4096];int n;while((n=i.read(b))!=-1)out.write(b,0,n);}r.body=out.toString("UTF-8");c.disconnect();return r;
    }
    static Result post(Gateway g,String path,JSONObject body) throws Exception{return http(g,path,"POST",body,true);}
    static void successes(Gateway g,Upstream u) throws Exception {
        Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));check(r.status==200&&r.body.contains("hello"),"chat: "+r.status+" "+r.body);check(u.path.equals("/api/agent/v3/llm_utils_chat"),"fixed origin path");
        JSONArray recent=UsageLedger.summary(1,"model").getJSONArray("recent");boolean found=false;for(int i=0;i<recent.length();i++){JSONObject row=recent.getJSONObject(i);if("trae-cn".equals(row.optString("prov"))&&"known".equals(row.optString("usageSource"))){check(row.optInt("in",-1)==4&&row.optInt("out",-1)==2,"usage values");check("unknown".equals(row.optString("cacheSource"))&&row.isNull("cacheRead"),"unknown cache not zero");found=true;break;}}check(found,"known ledger row");
        for(String key:new String[]{"reasoning_effort","reasoningEffort"}) for(boolean streaming:new boolean[]{false,true}) {
            for(String effort:new String[]{"medium","low","high","xhigh"}) {
                int before=u.count.get();Result effortResult=post(g,"/v1/chat/completions",chat("trae-cn/fixture",streaming).put(key,effort));
                check(effortResult.status==200&&u.count.get()==before+1,"effort reaches upstream once: "+key+" "+effort+" "+effortResult.body);
                JSONObject effortWire=new JSONObject(u.body);String expected=effort.equals("low")?"light":effort.equals("high")?"high":null;
                check(expected==null?!effortWire.has("reasoning_effort"):expected.equals(effortWire.optString("reasoning_effort")),"effort wire mapping "+effort);
                check(!effortWire.has("reasoningEffort"),"no camelCase effort on wire");
                check(!streaming||effortResult.body.contains("[DONE]"),"effort stream terminal");
            }
        }
        int invalidBefore=u.count.get();Result invalidEffort=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false).put("reasoning_effort",7));
        check(invalidEffort.status==400&&u.count.get()==invalidBefore,"invalid effort type stays local");
        u.mode="hold";u.wrote=new CountDownLatch(1);u.release=new CountDownLatch(1);
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+g.getListeningPort()+"/v1/chat/completions").openConnection();c.setReadTimeout(5000);c.setRequestProperty("Authorization","Bearer "+AUTH);c.setRequestProperty("Content-Type","application/json");c.setDoOutput(true);try(OutputStream o=c.getOutputStream()){o.write(bytes(chat("trae-cn/fixture",true).toString()));}check(c.getResponseCode()==200,"stream status");check("close".equalsIgnoreCase(c.getHeaderField("Connection")),"SSE response must close connection cleanly: "+c.getHeaderField("Connection"));byte[] first=new byte[2048];int n;ByteArrayOutputStream early=new ByteArrayOutputStream();while(!early.toString("UTF-8").contains("hello")){n=c.getInputStream().read(first);check(n>0,"stream ended before content");early.write(first,0,n);check(early.size()<65536,"stream prefix bounded");}check(u.release.getCount()==1,"stream before upstream terminal");u.release.countDown();ByteArrayOutputStream rest=new ByteArrayOutputStream();while((n=c.getInputStream().read(first))!=-1)rest.write(first,0,n);check(rest.toString("UTF-8").contains("[DONE]"),"stream terminal");c.disconnect();u.mode="ok";
        JSONObject image=chat("trae-cn/fixture",false);image.getJSONArray("messages").getJSONObject(0).put("content",new JSONArray().put(new JSONObject().put("type","image_url").put("image_url",new JSONObject().put("url","data:image/png;base64,YWJj"))));r=post(g,"/v1/chat/completions",image);check(r.status==200,"image status");String raw=u.body;check(raw.contains("YWJj"),"image bytes retained");JSONObject captured=new JSONObject(raw); String imageUrl=captured.getJSONArray("messages").getJSONObject(0).getJSONArray("content").getJSONObject(0).getJSONObject("image_url").getString("url");byte[] decoded=Base64.getDecoder().decode(imageUrl.substring(imageUrl.indexOf(',')+1));check(Arrays.equals(MessageDigest.getInstance("SHA-256").digest(decoded),MessageDigest.getInstance("SHA-256").digest(bytes("abc"))),"image hash");
        JSONObject unsupported=chat("trae-cn/fixture",false).put("response_format",new JSONObject().put("type","json_schema"));int before=u.count.get();r=post(g,"/v1/chat/completions",unsupported);check(r.status>=400&&u.count.get()==before,"unsupported parameter local");
        JSONObject badImage=chat("trae-cn/fixture",false);badImage.getJSONArray("messages").getJSONObject(0).put("content",new JSONArray().put(new JSONObject().put("type","image_url").put("image_url",new JSONObject().put("url","file:///invalid.png"))));before=u.count.get();r=post(g,"/v1/chat/completions",badImage);check(r.status>=400&&u.count.get()==before,"unsupported image local");
        JSONObject etaHistory=chat("trae-cn/fixture",false);etaHistory.getJSONArray("messages").put(new JSONObject().put("role","assistant").put("content","previous answer").put("reasoning_content","previous reasoning")).put(new JSONObject().put("role","user").put("content","next question"));
        r=post(g,"/v1/chat/completions",etaHistory);check(r.status==200,"Eta reasoning history accepted: "+r.body);
        u.mode="tool";JSONObject tools=new JSONObject("{\"model\":\"trae-cn/fixture\",\"messages\":[{\"role\":\"user\",\"content\":\"run\"}],\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"run\",\"parameters\":{\"type\":\"object\"}}}]}");r=post(g,"/v1/chat/completions",tools);check(r.status==200&&r.body.contains("call_fixture_123"),"chat tool id");
        JSONObject an=new JSONObject("{\"model\":\"trae-cn/fixture\",\"max_tokens\":100,\"messages\":[{\"role\":\"user\",\"content\":\"run\"}],\"tools\":[{\"name\":\"run\",\"input_schema\":{\"type\":\"object\"}}]}");r=post(g,"/v1/messages",an);check(r.status==200&&r.body.contains("call_fixture_123"),"anthropic tool id: "+r.status+" "+r.body);
        an.getJSONArray("messages").put(new JSONObject().put("role","assistant").put("content",new JSONArray().put(new JSONObject().put("type","tool_use").put("id","call_fixture_123").put("name","run").put("input",new JSONObject())))).put(new JSONObject().put("role","user").put("content",new JSONArray().put(new JSONObject().put("type","tool_result").put("tool_use_id","call_fixture_123").put("content","done"))));u.mode="ok";r=post(g,"/v1/messages",an);check(r.status==200&&u.body.contains("call_fixture_123"),"anthropic tool result roundtrip");u.mode="tool";
        JSONObject responses=new JSONObject("{\"model\":\"trae-cn/fixture\",\"input\":\"run\",\"tools\":[{\"type\":\"function\",\"name\":\"run\",\"parameters\":{\"type\":\"object\"}}]}");r=post(g,"/v1/responses",responses);check(r.status==200&&r.body.contains("call_fixture_123"),"responses tool id: "+r.status+" "+r.body);
        responses.put("input",new JSONArray().put(new JSONObject().put("type","message").put("role","user").put("content","run")).put(new JSONObject().put("type","function_call").put("call_id","call_fixture_123").put("name","run").put("arguments","{}")).put(new JSONObject().put("type","function_call_output").put("call_id","call_fixture_123").put("output","done")));u.mode="ok";r=post(g,"/v1/responses",responses);check(r.status==200&&u.body.contains("call_fixture_123"),"responses tool result roundtrip");
        // A summary turn drops the tools: the past call still goes out, as Trae's text form.
        JSONObject summary=new JSONObject("{\"model\":\"trae-cn/fixture\",\"messages\":[{\"role\":\"user\",\"content\":\"run\"},{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"call_fixture_123\",\"type\":\"function\",\"function\":{\"name\":\"run\",\"arguments\":\"{}\"}}]},{\"role\":\"tool\",\"tool_call_id\":\"call_fixture_123\",\"content\":\"done\"}]}");
        r=post(g,"/v1/chat/completions",summary);check(r.status==200,"tool history without tools: "+r.status+" "+r.body);
        check(u.body.contains("<tool_call>")&&u.body.contains("Result of run (call call_fixture_123):"),"text form went upstream: "+u.body);
        u.mode="ok";
    }
    static JSONArray messagesBlocks(Result response, boolean stream) throws Exception {
        if (!stream) return new JSONObject(response.body).getJSONArray("content");
        JSONArray blocks = new JSONArray();
        java.util.Map<Integer, StringBuilder> arguments = new java.util.HashMap<>();
        for (String line : response.body.split("\n")) {
            if (!line.startsWith("data: ")) continue;
            JSONObject event = new JSONObject(line.substring(6));
            if ("content_block_start".equals(event.optString("type"))) {
                blocks.put(event.getInt("index"), event.getJSONObject("content_block"));
            } else if ("content_block_delta".equals(event.optString("type"))) {
                int index = event.getInt("index");
                JSONObject delta = event.getJSONObject("delta"), block = blocks.getJSONObject(index);
                if ("input_json_delta".equals(delta.optString("type")))
                    arguments.computeIfAbsent(index, (key) -> new StringBuilder()).append(delta.getString("partial_json"));
                else if ("thinking_delta".equals(delta.optString("type")))
                    block.put("thinking", block.optString("thinking", "") + delta.getString("thinking"));
            }
        }
        for (java.util.Map.Entry<Integer, StringBuilder> arg : arguments.entrySet())
            blocks.getJSONObject(arg.getKey()).put("input", new JSONObject(arg.getValue().toString()));
        return blocks;
    }
    static void replayMessagesTools(Gateway g, Upstream u) throws Exception {
        for (boolean stream : new boolean[]{false, true}) {
            JSONObject request = chat("trae-cn/fixture", stream).put("max_tokens", 256)
                    .put("tools", new JSONArray().put(new JSONObject().put("name", "run")
                            .put("input_schema", new JSONObject().put("type", "object"))));
            u.mode = "tool-thinking";
            int before = u.count.get();
            Result first = post(g, "/v1/messages", request);
            check(first.status == 200 && u.count.get() == before + 1, "first Messages request reaches upstream once");
            check(stream ? first.body.contains("event: message_stop") : "tool_use".equals(new JSONObject(first.body).optString("stop_reason")), "tool turn ends correctly");
            JSONArray blocks = messagesBlocks(first, stream);
            JSONObject tool = null;
            for (int i=0; i<blocks.length(); i++) if ("tool_use".equals(blocks.getJSONObject(i).optString("type"))) tool=blocks.getJSONObject(i);
            check(tool != null && "call_qa_replay".equals(tool.optString("id")) && "run".equals(tool.optString("name")) && tool.getJSONObject("input").getInt("number") == 7, "tool identity and exact arguments survive");
            request.getJSONArray("messages").put(new JSONObject().put("role", "assistant").put("content", blocks))
                    .put(new JSONObject().put("role", "user").put("content", new JSONArray().put(new JSONObject()
                            .put("type", "tool_result").put("tool_use_id", tool.getString("id")).put("content", "qa-tool-result-49"))));
            u.mode = "ok";
            Result second = post(g, "/v1/messages", request);
            check(second.status == 200 && u.count.get() == before + 2 && second.body.contains("hello"), "unmodified Messages tool history must replay successfully, stream=" + stream + ", status=" + second.status);
            check(stream ? second.body.contains("event: message_stop") : "end_turn".equals(new JSONObject(second.body).optString("stop_reason")), "tool result completes normally");
            check(u.body.contains("call_qa_replay") && u.body.contains("qa-tool-result-49"), "tool ID and result reach Trae");
            check(blocks.length() == 1 && !first.body.contains("qa-unsigned-thought"), "no unsigned thinking in replayable Messages");
            JSONObject protectedRequest = new JSONObject(request.toString());
            protectedRequest.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
                    .put(new JSONObject().put("type", "thinking").put("thinking", "foreign-native").put("signature", "signed-fixture"));
            check(post(g, "/v1/messages", protectedRequest).status == 400 && u.count.get() == before + 2, "native-only signed history still fails closed on Trae");
            u.mode = "thinking-only";
            Result only = post(g, "/v1/messages", chat("trae-cn/fixture", stream).put("max_tokens", 256));
            check(stream ? only.body.contains("event: error") && !only.body.contains("event: message_stop") : only.status == 502, "suppressed thought alone never becomes successful empty output");
            u.mode = "tool-thinking";
            JSONObject chatTool = chat("trae-cn/fixture", stream).put("tools", new JSONArray().put(new JSONObject().put("type", "function")
                    .put("function", new JSONObject().put("name", "run").put("parameters", new JSONObject().put("type", "object")))));
            Result unchanged = post(g, "/v1/chat/completions", chatTool);
            check(unchanged.status == 200 && unchanged.body.contains("qa-unsigned-thought") && unchanged.body.contains("call_qa_replay"), "Chat still exposes reasoning and tools");
        }
        u.mode = "ok";
        System.out.println("Trae Messages replay: JSON and SSE round trips, native protection and no empty success PASS");
    }
    static void structuredOutput(Gateway gateway, Upstream upstream) throws Exception {
        JSONObject simple = new JSONObject().put("type", "json_object");
        JSONObject schema = new JSONObject("{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\",\"enum\":[\"work-12\"]},\"note\":{\"type\":\"string\"}},\"required\":[\"id\",\"note\"],\"additionalProperties\":false}");
        JSONObject properties = schema.getJSONObject("properties");
        schema.put("$defs", new JSONObject().put("TicketId", properties.getJSONObject("id")));
        properties.put("id", new JSONObject().put("$ref", "#/$defs/TicketId"));
        JSONObject descriptor = new JSONObject().put("name", "ticket").put("strict", true).put("schema", schema);
        JSONObject strict = new JSONObject().put("type", "json_schema").put("json_schema", descriptor);
        upstream.mode = "format-ok";
        for (JSONObject format : new JSONObject[]{simple, strict}) for (boolean stream : new boolean[]{false, true}) {
            JSONObject request = chat("trae-cn/fixture", stream).put("response_format", format);
            int before = upstream.count.get();
            Result result = post(gateway, "/v1/chat/completions", request);
            check(result.status == 200 && upstream.count.get() == before + 1, "structured format one upstream send: " + result.body);
            JSONObject wire = new JSONObject(upstream.body);
            JSONObject system = wire.getJSONArray("messages").getJSONObject(0);
            check(!wire.has("response_format") && "system".equals(system.getString("role")), "format translated to system message");
            check(system.toString().contains("JSON object"), "format instruction reaches Trae");
            check(result.body.contains("work-12") && result.body.contains("<tool_call>literal") && !result.body.contains("```"), "validated JSON preserved and unfenced: " + result.body);
            if (stream) check(result.body.contains("[DONE]") && result.body.contains("\"finish_reason\":\"stop\""), "valid structured stream terminal");
            else check(new JSONObject(new JSONObject(result.body).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")).getString("note").equals("<tool_call>literal</tool_call>"), "structured completion parsed by client");
        }
        JSONObject responses = new JSONObject().put("model", "trae-cn/fixture").put("input", "extract ticket")
                .put("text", new JSONObject().put("format", new JSONObject(descriptor.toString()).put("type", "json_schema")));
        Result result = post(gateway, "/v1/responses", responses);
        check(result.status == 200 && result.body.contains("work-12") && result.body.contains("completed"), "Responses schema route: " + result.body);
        JSONObject anthropic = new JSONObject().put("model", "trae-cn/fixture").put("max_tokens", 512)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "extract ticket")))
                .put("output_config", new JSONObject().put("format", new JSONObject().put("type", "json_schema").put("schema", schema)));
        result = post(gateway, "/v1/messages", anthropic);
        check(result.status == 200 && result.body.contains("work-12"), "Messages schema route: " + result.body);
        upstream.mode = "format-bad";
        for (boolean stream : new boolean[]{false, true}) {
            int before = upstream.count.get();
            result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", stream).put("response_format", strict));
            check(result.status == 502 && upstream.count.get() == before + 1 && result.body.contains("invalid structured output"), "schema mismatch failed before success without replay: " + result.body);
        }
        upstream.mode = "format-bad-after-reasoning";
        int sentBeforeFailure = upstream.count.get();
        result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", true).put("response_format", strict));
        check(result.status == 200 && upstream.count.get() == sentBeforeFailure + 1
                && result.body.contains("checking format") && result.body.contains("invalid structured output")
                && !result.body.contains("[DONE]") && !result.body.contains("work-12"), "a late format failure is an incomplete stream: " + result.body);
        upstream.mode = "format-prose";
        result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", false).put("response_format", simple));
        check(result.status == 502 && !result.body.contains("not JSON"), "non-JSON object rejected");
        upstream.mode = "format-length";
        result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", true).put("response_format", strict));
        check(result.status == 200 && result.body.contains("\"finish_reason\":\"length\"") && result.body.contains("[DONE]"), "length terminal remains visible: " + result.body);
        upstream.mode = "tool";
        JSONObject tool = new JSONObject().put("type", "function").put("function",
                new JSONObject().put("name", "run").put("parameters", new JSONObject().put("type", "object")));
        result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", true).put("response_format", strict).put("tools", new JSONArray().put(tool)));
        check(result.status == 200 && result.body.contains("call_fixture_123") && result.body.contains("[DONE]"), "tool turn remains valid under strict final format: " + result.body);
        int before = upstream.count.get();
        schema.put("unsupported_constraint", true);
        result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", false).put("response_format", strict));
        check(result.status == 400 && upstream.count.get() == before, "unknown constraint rejected before sending");
        upstream.mode = "ok";
    }

    static String sessionRequest(Gateway g, Upstream u, JSONObject request, String session) throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+g.getListeningPort()+"/v1/chat/completions").openConnection();
        c.setConnectTimeout(5000); c.setReadTimeout(10000); c.setRequestProperty("Authorization","Bearer "+AUTH);
        c.setRequestProperty("Content-Type","application/json"); if(session!=null)c.setRequestProperty("x-session-id",session);
        c.setDoOutput(true);try(OutputStream o=c.getOutputStream()){o.write(bytes(request.toString()));}
        int status=c.getResponseCode();try(InputStream in=status>=400?c.getErrorStream():c.getInputStream()){while(in.read()!=-1){}}
        c.disconnect();check(status==200,"session request status "+status);return new JSONObject(u.body).getString("session_id");
    }
    static void sessions(Path dir, Upstream u, Upstream fallback) throws Exception {
        JSONObject cfg=config(fallback), other=config(fallback);
        other.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).put("id","other-account");
        Path d1=Files.createDirectory(dir.resolve("session-a")), d2=Files.createDirectory(dir.resolve("session-b"));
        try(Gateway a=new Gateway(cfg,d1,u); Gateway b=new Gateway(other,d2,u)) {
            JSONObject first=chat("trae-cn/fixture",false), next=chat("trae-cn/fixture",false);
            next.getJSONArray("messages").put(new JSONObject().put("role","assistant").put("content","answer")).put(new JSONObject().put("role","user").put("content","next"));
            String named=sessionRequest(a,u,first,"conversation-a");
            check(named.equals(sessionRequest(a,u,next,"conversation-a")),"named session continues across turns");
            check(!named.equals(sessionRequest(a,u,first,"conversation-b")),"named conversations separated");
            check(!named.equals(sessionRequest(b,u,first,"conversation-a")),"accounts separated");
            String fallbackId=sessionRequest(a,u,first,null);
            check(fallbackId.equals(sessionRequest(a,u,next,null)),"first user fallback continues across turns");
            check(!fallbackId.equals(sessionRequest(b,u,first,null)),"fallback accounts separated");
            JSONObject empty=chat("trae-cn/fixture",false).put("messages",new JSONArray());
            String one=sessionRequest(a,u,empty,null), two=sessionRequest(a,u,empty,null);
            check(!one.equals(two),"unnamed empty history must get a fresh session per request");
            JSONObject blank=chat("trae-cn/fixture",false);blank.getJSONArray("messages").getJSONObject(0).put("content","   ");
            check(!sessionRequest(a,u,blank,null).equals(sessionRequest(a,u,blank,null)),"blank text is random");
            JSONObject imageOnly=chat("trae-cn/fixture",false);imageOnly.getJSONArray("messages").getJSONObject(0).put("content",new JSONArray().put(new JSONObject().put("type","image_url").put("image_url",new JSONObject().put("url","data:image/png;base64,YWJj"))));
            check(!sessionRequest(a,u,imageOnly,null).equals(sessionRequest(a,u,imageOnly,null)),"image-only is random");
            try(Gateway restarted=new Gateway(cfg,d1,u)) {
                check(named.equals(sessionRequest(restarted,u,first,"conversation-a")),"named session survives gateway restart");
                check(fallbackId.equals(sessionRequest(restarted,u,first,null)),"fallback survives gateway restart");
            }
        }
    }
    static void failures(Gateway g,Upstream u,Upstream backup) throws Exception {
        for(String mode:new String[]{"401","400","json","truncated","error"}) {u.mode=mode;int before=u.count.get(),fallback=backup.count.get();Result r=post(g,"/v1/chat/completions",chat("group/fixture",false));check(r.status>=400,"failure status "+mode+" "+r.status);check(u.count.get()==before+1&&backup.count.get()==fallback,"no replay or fallback "+mode);}
        u.mode="ok";check(post(g,"/v1/chat/completions",chat("trae-cn/fixture",false)).status==200,"admission released after failures");
        u.mode="rate";int before=u.count.get();Result rate=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));check(rate.status==429 && rate.body.contains("4011"),"SSE first error mapped before HTTP success");check(u.count.get()==before+1,"single rate request");
        rate=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));check(rate.status==429 && u.count.get()==before+1,"account rate cooldown no network");
    }
    static void api(Gateway g,Upstream u,JSONObject config) throws Exception {
        check(RoutingSetupOfflineTest.status(g.inner,"192.168.1.2","/api/auth/trae-cn/init","GET","",null)==401,"init remote auth");Result r=http(g,"/api/auth/trae-cn/init","GET",null,true);check(r.status==200&&new JSONObject(r.body).getString("url").startsWith("https://"),"init URL");
        int before=u.count.get();r=post(g,"/api/trae/checkin",new JSONObject());check(r.status==400,"checkin missing account");
        config.getJSONArray("providers").getJSONObject(0).put("accounts",new JSONArray());r=post(g,"/api/auth/trae-cn/sync-models",new JSONObject());check(r.status>=400||!new JSONObject(r.body).optBoolean("ok",true),"zero account sync fails");check(u.count.get()==before,"control calls no upstream");
        check(post(g,"/api/auth/trae-cn/add",new JSONObject().put("token","synthetic")).status==400,"token-only import rejected");
    }
    /** The code an error names, in a body or in a status: what moves on, what is final, and what is 502. */
    static void verdicts(Path dir,Upstream u,Upstream backup) throws Exception {
        try(Gateway g=new Gateway(config(backup),Files.createDirectory(dir.resolve("verdicts")),u)) {
            // Positive: a wrong-function code in a 200 body asks the next candidate, exactly once.
            for(String mode:new String[]{"jw200_4001","jw200_1005"}) {
                u.mode=mode;u.failFirst=1;int before=u.count.get();int seenStart=u.seen.size();
                Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
                check(r.status==200&&r.body.contains("hello"),"a named wrong function in a 200 body is retried: "+mode+" "+r.status+" "+r.body);
                check(u.count.get()==before+2,"exactly one next candidate: "+mode+" "+(u.count.get()-before));
                check("chat_v3".equals(wire(u,seenStart).optString("function"))&&"solo_work_lite".equals(wire(u,seenStart+1).optString("function")),"the plugin's candidate order after a named 200: "+mode);
            }
            // …and a stream after it answers too.
            u.mode="jw200_4001";u.failFirst=1;int before=u.count.get();
            Result streamed=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(streamed.status==200&&streamed.body.contains("[DONE]")&&u.count.get()==before+2,"a named 200 retries before HTTP success: "+streamed.status+" "+streamed.body);
            // Negative: nothing else a body names is replayed, re-asked of another provider, or answered
            // under a different code's status.
            String[][] final_={{"jn200_4008","429"},{"jn200_1001","401"},{"jn400_4008","429"},{"jn400_1001","401"},{"jn500_4001","500"},{"jn403_quota","429"},{"json","502"}};
            for(String[] c:final_) {
                u.mode=c[0];u.failFirst=0;int attempts=u.count.get(),fallback=backup.count.get();
                Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
                check(String.valueOf(r.status).equals(c[1]),"a named "+c[0]+" answers "+c[1]+": "+r.status+" "+r.body);
                check(u.count.get()==attempts+1,"no replay for "+c[0]+": "+(u.count.get()-attempts));
                check(backup.count.get()==fallback,"no other provider was asked for "+c[0]);
                check(!r.body.contains("计费")&&!r.body.contains("billed"),"no billing claim for "+c[0]+": "+r.body);
            }
            // Every candidate once, then the code's own status: 4001 is not a quota answer.
            u.mode="jw200_4001";u.failFirst=7;before=u.count.get();
            Result bounded=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(bounded.status==502&&u.count.get()==before+7,"a named 200 is bounded to one pass: "+bounded.status+" "+(u.count.get()-before));
            checkRejections(bounded,u,before,200);
            u.mode="wrong4001";u.failFirst=7;before=u.count.get();
            Result rejected=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(rejected.status==400&&u.count.get()==before+7,"upstream 400 stays 400 after all candidates");
            checkRejections(rejected,u,before,400);
            u.mode="sse4001";u.failFirst=7;before=u.count.get();
            Result sseRejected=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(sseRejected.status==400&&u.count.get()==before+7,"priming rejection stays a pre-stream error");
            checkRejections(sseRejected,u,before,200);
            u.mode="ok";u.failFirst=0;
            check(post(g,"/v1/chat/completions",chat("trae-cn/fixture",false)).status==200,"a named failure leaves no cooldown");
        }
    }
    private static void checkRejections(Result result, Upstream u, int first, int upstreamHttp) throws Exception {
        JSONObject diagnostic=new JSONObject(result.body).getJSONObject("error").getJSONObject("trae");
        check(diagnostic.getBoolean("account_catalog_match") && "trae-api-cn.mchost.guru".equals(diagnostic.getString("host")),"fixed diagnostics host and catalog match");
        JSONArray rejected=diagnostic.getJSONArray("rejections");
        check(rejected.length()==7,"each rejected candidate recorded once");
        for(int i=0;i<rejected.length();i++) {
            JSONObject item=rejected.getJSONObject(i);
            check(wire(u,first+i).getString("function").equals(item.getString("function"))
                    && item.getInt("http_status")==upstreamHttp && "4001".equals(item.getString("code")),"record actual rejection in order");
        }
        check(!result.body.contains(TOKEN) && !result.body.contains("synthetic function")
                && !result.body.contains("fixture-uid"),"no credentials or raw upstream message");
    }
    /** A client that goes away mid-answer: Trae's connection is closed and no other candidate is asked. */
    static void cancel(Path dir,Upstream u,Upstream backup) throws Exception {
        try(Gateway g=new Gateway(config(backup),Files.createDirectory(dir.resolve("cancel")),u)) {
            u.mode="cancel";u.release=new CountDownLatch(1);u.wrote=new CountDownLatch(1);u.closedByGateway.set(0);
            int before=u.count.get(),fallback=backup.count.get();
            Socket client=new Socket("127.0.0.1",g.getListeningPort());
            client.setSoLinger(true,0); client.setSoTimeout(10000);
            try {
                String body=chat("trae-cn/fixture",true).toString();
                byte[] raw=bytes(body);
                OutputStream out=client.getOutputStream();
                out.write(bytes("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:"+g.getListeningPort()+"\r\nAuthorization: Bearer "+AUTH+"\r\nContent-Type: application/json\r\nAccept-Encoding: identity\r\nContent-Length: "+raw.length+"\r\n\r\n"));
                out.write(raw); out.flush();
                InputStream in=client.getInputStream(); ByteArrayOutputStream seen=new ByteArrayOutputStream(); byte[] b=new byte[1024]; int n;
                while(!seen.toString("UTF-8").contains("hello")) { n=in.read(b); check(n>0,"stream ended before content"); seen.write(b,0,n); check(seen.size()<65536,"stream prefix bounded"); }
            } finally { client.close(); }// linger 0: a reset, so the gateway's next write fails
            u.release.countDown();
            long end=System.currentTimeMillis()+15000L;
            while(u.closedByGateway.get()==0 && System.currentTimeMillis()<end) Thread.sleep(20);
            check(u.closedByGateway.get()==1,"the cancelled answer's Trae connection is closed: "+u.closedByGateway.get());
            check(u.count.get()==before+1,"a cancelled answer asks no other candidate: "+(u.count.get()-before));
            check(backup.count.get()==fallback,"a cancelled answer fails over to nobody");
            u.mode="ok";u.release.countDown();
            check(post(g,"/v1/chat/completions",chat("trae-cn/fixture",false)).status==200,"the gateway serves after a cancelled stream");
        }
    }
    static JSONObject wire(Upstream u,int index) throws Exception { return new JSONObject(u.seen.get(index)); }
    static String identity(String header) {
        StringBuilder out=new StringBuilder();
        for(String line:header.split("\r\n")) { String l=line.toLowerCase(Locale.ROOT);
            if(l.startsWith("authorization:")||l.startsWith("x-cloudide-token:")||l.startsWith("x-ide-token:")||l.startsWith("x-uid:")) out.append(line).append('\n'); }
        return out.toString();
    }
    static String rawStream(Gateway g,JSONObject body) throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+g.getListeningPort()+"/v1/chat/completions").openConnection();
        c.setConnectTimeout(5000);c.setReadTimeout(10000);c.setRequestProperty("Authorization","Bearer "+AUTH);
        c.setRequestProperty("Accept-Encoding","identity");c.setRequestProperty("Content-Type","application/json");c.setDoOutput(true);
        try(OutputStream o=c.getOutputStream()){o.write(bytes(body.toString()));}
        check(c.getResponseCode()==200,"stream status after content");
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(InputStream in=c.getInputStream()){byte[] b=new byte[1024];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
        catch(IOException ended) { }
        finally { c.disconnect(); }
        return out.toString("UTF-8");
    }
    /** 4001/4023/1005 before the answer begins: the next function, in the plugin's order, once. */
    static void functions(Path dir,Upstream u,Upstream fallback) throws Exception {
        JSONObject cfg=config(fallback); Path d=Files.createDirectory(dir.resolve("functions"));
        try(Gateway g=new Gateway(cfg,d,u)) {
            u.mode="wrong4001";u.failFirst=1;int before=u.count.get();int seenStart=u.seen.size();
            Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==200&&r.body.contains("hello"),"4001 retried to the next function: "+r.status+" "+r.body);
            check(u.count.get()==before+2,"one retry, no more: "+(u.count.get()-before));
            check(u.seen.size()==seenStart+2,"two attempts recorded");
            JSONObject first=wire(u,seenStart), second=wire(u,seenStart+1);
            check("chat_v3".equals(first.optString("function")),"the function whose list names the model goes first: "+first.optString("function"));
            check("solo_work_lite".equals(second.optString("function")),"then the site's own order: "+second.optString("function"));
            check("fixture__dev".equals(first.optString("model_name")) && first.optInt("max_tokens") == 4096,
                    "the catalog function sends its dev name and output limit");
            check(!second.has("model_name") && !second.has("max_tokens"),
                    "the alternate function does not inherit the catalog function's dev name or default limit");
            u.failFirst=1;
            int requestedStart=u.seen.size();
            Result explicit=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false).put("max_tokens",5000));
            check(explicit.status==200 && u.seen.size()==requestedStart+2,"explicit limit survives the same fallback");
            check(wire(u,requestedStart).optInt("max_tokens")==4096 && wire(u,requestedStart+1).optInt("max_tokens")==5000,
                    "only the catalog function applies its model cap to the explicit limit");
            check(!first.optString("session_id").isEmpty()&&first.optString("session_id").equals(second.optString("session_id")),"the same conversation across candidates");
            check(first.optString("config_name").equals(second.optString("config_name"))&&first.optString("model").equals(second.optString("model")),"the same model across candidates");
            check(first.getJSONArray("messages").toString().equals(second.getJSONArray("messages").toString()),"the same messages across candidates");
            String auth=identity(u.seenHeaders.get(seenStart));
            String auth2=identity(u.seenHeaders.get(seenStart+1));
            String lower=auth.toLowerCase(Locale.ROOT);
            check(lower.contains("authorization:")&&lower.contains("x-uid:")&&lower.contains("x-ide-token:")&&auth.equals(auth2),"the same account across candidates");
            check(u.seenHeaders.get(seenStart).toLowerCase(Locale.ROOT).contains("connection: close"),"Trae inference disables stale keep-alive reuse");
            u.failFirst=6;before=u.count.get();seenStart=u.seen.size();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==200&&u.count.get()==before+7,"every candidate once, then the answer: "+(u.count.get()-before));
            String[] order={"chat_v3","solo_work_lite","solo_agent","solo_agent_lite","solo_coder","builder_v3","builder"};
            for(int i=0;i<order.length;i++) check(order[i].equals(wire(u,seenStart+i).optString("function")),"candidate order "+i+": "+wire(u,seenStart+i).optString("function"));
            u.failFirst=1;before=u.count.get();seenStart=u.seen.size();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==200&&u.count.get()==before+2,"the remembered function is retried once");
            check("chat_v3".equals(wire(u,seenStart).optString("function")),"the list's function still goes first");
            check("builder".equals(wire(u,seenStart+1).optString("function")),"the function that answered goes before the rest: "+wire(u,seenStart+1).optString("function"));
            u.failFirst=7;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==400&&u.count.get()==before+7,"candidates bounded to one pass: "+r.status+" "+(u.count.get()-before));
            u.mode="ok";u.failFirst=0;
            check(post(g,"/v1/chat/completions",chat("trae-cn/fixture",false)).status==200,"a rejected function leaves no cooldown");
            u.mode="sse4001";u.failFirst=1;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(r.status==200&&r.body.contains("hello")&&r.body.contains("[DONE]"),"a first event that is 4001 is retried before HTTP 200: "+r.status+" "+r.body);
            check(u.count.get()==before+2,"first-event 4001 retried once");
            u.mode="sse1005";u.failFirst=1;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(r.status==200&&r.body.contains("hello")&&r.body.contains("[DONE]"),"a first event that is 1005 is retried before HTTP 200");
            check(u.count.get()==before+2,"first-event 1005 retried once");
            u.mode="ok";u.failFirst=0;before=u.count.get();
            check(post(g,"/v1/chat/completions",chat("trae-cn/fixture",false)).status==200&&u.count.get()==before+1,"a rejected first event leaves no cooldown");
            // A rejected candidate's tokens are never counted: only the function that answered books usage.
            int rowsBeforeUsageTest=UsageLedger.summary(1,"model").getInt("rows");
            u.mode="sseusage4001";u.failFirst=1;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(r.status==200&&r.body.contains("[DONE]")&&u.count.get()==before+2,"a used candidate is retried once");
            JSONObject sumAfterUsageTest=UsageLedger.summary(1,"model");
            for(int wait=0;wait<200 && sumAfterUsageTest.getInt("rows")<=rowsBeforeUsageTest;wait++) {
                Thread.sleep(10);
                sumAfterUsageTest=UsageLedger.summary(1,"model");
            }
            JSONArray recent=sumAfterUsageTest.getJSONArray("recent");
            for(int i=0;i<recent.length();i++) { JSONObject row=recent.getJSONObject(i); check(!(row.optInt("in",-1)==111||row.optInt("out",-1)==7),"a rejected candidate's tokens are not booked: "+row); }
            JSONObject booked=recent.getJSONObject(0);
            check("trae-cn".equals(booked.optString("prov"))&&booked.isNull("in")&&booked.isNull("out"),"an answer without usage is not given the rejected candidate's: "+booked);
            u.mode="late4001";u.failFirst=0;before=u.count.get();
            String partial=rawStream(g,chat("trae-cn/fixture",true));
            check(u.count.get()==before+1,"no retry once content was produced: "+(u.count.get()-before));
            check(partial.contains("partial")&&!partial.contains("[DONE]"),"the delivered text is not retracted");
            u.mode="wrong4008";u.failFirst=1;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==429&&u.count.get()==before+1,"4008 is a quota answer, not a wrong function: "+r.status+" "+(u.count.get()-before));
            u.mode="sse4001";u.failFirst=7;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(r.status==400&&u.count.get()==before+7,"every candidate tried once, then 400: "+r.status+" "+(u.count.get()-before));
            // 6x 1005 (rate/quota -> 429) followed by trailing 4001 on last candidate must keep 429, not mask as 400.
            u.mode="mixed1005_4001";u.failFirst=7;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==429&&u.count.get()==before+7&&r.body.contains("1005"),"trailing 4001 must not mask earlier 1005 rate limit: "+r.status+" "+r.body);
            u.mode="ok";u.failFirst=0;
        }
        JSONObject guarded = config(fallback).put("guard", new JSONObject().put("enabled", true).put("maxOutputTokens", 32));
        try (Gateway g = new Gateway(guarded, Files.createDirectory(dir.resolve("functions-guarded")), u)) {
            for (String outputField : new String[]{"", "max_tokens", "max_completion_tokens"}) {
                u.mode = "wrong4001";
                u.failFirst = 1;
                int start = u.seen.size();
                JSONObject request = chat("trae-cn/fixture", false);
                if (!outputField.isEmpty()) request.put(outputField, 5000);
                Result result = post(g, "/v1/chat/completions", request);
                check(result.status == 200 && u.seen.size() == start + 2, "guarded request follows the same fallback");
                check(wire(u, start).optInt("max_tokens") == 32 && wire(u, start + 1).optInt("max_tokens") == 32,
                        "Guard limits both functions with " + (outputField.isEmpty() ? "no client limit" : outputField));
            }
        }
        // A catalog function this build doesn't know is asked as the catalog said, never replaced.
        JSONObject unknown=config(fallback);
        unknown.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).getJSONObject("modelMeta").getJSONObject("fixture").put("function","future_fn");
        try(Gateway g=new Gateway(unknown,Files.createDirectory(dir.resolve("functions-unknown")),u)) {
            u.mode="ok";u.failFirst=0;int before=u.count.get();int seenStart=u.seen.size();
            Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==200&&u.count.get()==before+1,"an unknown catalog function is still served: "+r.status);
            check("future_fn".equals(wire(u,seenStart).optString("function")),"the catalog's function is never replaced: "+wire(u,seenStart).optString("function"));
        }
        // A blank one is the protocol's own local rejection: nothing is sent for it.
        JSONObject blank=config(fallback);
        blank.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).getJSONObject("modelMeta").getJSONObject("fixture").put("function","");
        try(Gateway g=new Gateway(blank,Files.createDirectory(dir.resolve("functions-blank")),u)) {
            u.mode="ok";u.failFirst=0;int before=u.count.get();
            Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==400&&u.count.get()==before,"a blank catalog function stays a local rejection: "+r.status+" "+r.body);
        }
    }
    static void ideCatalog(Path dir,Upstream u,Upstream fallback) throws Exception {
        String origin="http://127.0.0.1:"+u.server.getLocalPort();
        TraeAuth.setFixtureBase(origin);
        try(Gateway g=new Gateway(config(fallback),Files.createDirectory(dir.resolve("ide")),u)) {
            String path="/api/auth/trae-cn/sync-models";
            int start=u.count.get();
            JSONObject result=new JSONObject(post(g,path,new JSONObject()).body);
            check(result.optBoolean("ok")&&result.getJSONArray("models").toString().equals("[\"fixture\",\"ide-only\",\"ide-only-max\"]"),"shared, visible and hidden results: "+result);
            check(u.count.get()==start+2&&u.seen.get(start).equals(u.seen.get(start+1)),"paired batch bodies");
            checkTraeVersion(u.seenHeaders.get(start),"0.1.69","20260917");
            checkTraeVersion(u.seenHeaders.get(start+1),"3.4.30","20261201");
            for(String name:new String[]{"fixture","ide-only","ide-only-max"}) {
                boolean ide=!name.equals("fixture");
                for(boolean stream:new boolean[]{false,true}) {
                    Result reply=post(g,"/v1/chat/completions",chat("trae-cn/"+name,stream));
                    check(reply.status==200&&reply.body.contains("hello")&&(!stream||reply.body.contains("[DONE]")),"chat complete: "+reply.body);
                    JSONObject request=new JSONObject(u.body);
                    String wireModel=name.endsWith("-max")?"ide-only__max":name+"__dev";
                    check(request.optString("model_name").equals(wireModel),"correct account model route: "+request);
                    check(request.optString("function").equals(ide?"solo_agent":"chat_v3"),"correct function");
                    checkTraeVersion(u.seenHeaders.get(u.seenHeaders.size()-1),ide?"3.4.30":"0.1.69",ide?"20261201":"20260917");
                }
            }
            u.mode="catalog-ide-failed";
            start=u.count.get();
            result=new JSONObject(post(g,path,new JSONObject()).body);
            check(result.optBoolean("ok")&&result.getJSONArray("models").toString().equals("[\"fixture\"]"),"optional 401 leaves the SOLO catalog: "+result);
            check(u.count.get()==start+2,"optional 401 does not refresh or retry");
            start=u.count.get();
            String claims=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes("{\"data\":{\"scope\":\"saas\"}}"));
            JSONObject saas=new JSONObject().put("token","e30."+claims+".sig");
            result=TraeModels.sync(saas,NetworkPolicy.capture(),null);
            check(result.getJSONArray("models").toString().equals("[\"fixture\"]")&&u.count.get()==start+1,"SaaS does not use the new IDE path");
        } finally {
            u.mode="ok";
            TraeAuth.setFixtureBase(null);
        }
    }

    static void checkTraeVersion(String headers,String version,String code) {
        String lower=headers.toLowerCase(Locale.ROOT);
        for(String prefix:new String[]{"x-app-","x-ide-"}) {
            check(lower.contains(prefix+"version: "+version+"\r\n"),"client version "+prefix);
            check(lower.contains(prefix+"version-code: "+code+"\r\n"),"client version code "+prefix);
        }
    }

    public static void main(String[] args) throws Exception {
        GatewayServer.TraeRateHistory history = new GatewayServer.TraeRateHistory();
        history.asked(0);
        check(history.refused(0) == 60, "first 4011 is short");
        history.asked(1_799_999);
        check(history.refused(1_799_999) == 60, "4011 below threshold");
        history.asked(1_800_000);
        check(history.refused(1_800_000) == 1800, "persistent 4011");
        history.answered();
        history.asked(1_810_000);
        check(history.refused(1_810_000) == 60, "successful reply resets 4011 history");
        history.answered();
        history.asked(3_610_000);
        check(history.refused(3_610_000) == 1800, "4011 after long idle");
        Path dir=Files.createTempDirectory("trae-gateway-http");UsageLedger.init(dir.toFile());GatewayManagementCredential.init(dir.toFile());
        try(Upstream u=new Upstream();Upstream fallback=new Upstream()){if(args.length>0 && args[0].equals("--sessions")) sessions(dir,u,fallback); else if(args.length>0 && args[0].equals("--functions")) functions(dir,u,fallback); else if(args.length>0 && args[0].equals("--verdicts")) verdicts(dir,u,fallback); else if(args.length>0 && args[0].equals("--cancel")) cancel(dir,u,fallback); else {JSONObject cfg=config(fallback);try(Gateway g=new Gateway(cfg,dir,u)){successes(g,u);replayMessagesTools(g,u);structuredOutput(g,u);failures(g,u,fallback);api(g,u,cfg);}u.mode="ok";sessions(dir,u,fallback);functions(dir,u,fallback);verdicts(dir,u,fallback);cancel(dir,u,fallback);ideCatalog(dir,u,fallback);}}
        System.out.println("TraeGatewayHttpTest OK");
    }
}
