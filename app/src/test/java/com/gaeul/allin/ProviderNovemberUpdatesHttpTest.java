package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;

public final class ProviderNovemberUpdatesHttpTest {
    private static void check(boolean condition,String detail) {
        if(!condition)throw new AssertionError(detail);
    }

    private static String sse(JSONObject frame) {return "data: "+frame+"\n\n";}
    private static final String DONE="data: [DONE]\n\n";

    private static JSONObject usage(int input,int output,int read) {
        return new JSONObject().put("prompt_tokens",input).put("completion_tokens",output)
            .put("cacheReadTokens",read).put("cache_write_tokens",6).put("total_tokens",input+output+read+6);
    }

    private static void catPaw(java.nio.file.Path ledger) throws Exception {
        JSONObject provider=VendorPolicyGatewayHttpTest.provider("catpaw","catpaw","https://example.invalid","auto");
        provider.put("accounts",new JSONArray().put(new JSONObject().put("id","cat-fixture").put("token","fixture").put("enabled",true)));
        try(VendorPolicyGatewayHttpTest.Upstream u=new VendorPolicyGatewayHttpTest.Upstream((req,n)->null);
            VendorPolicyGatewayHttpTest.Gateway g=new VendorPolicyGatewayHttpTest.Gateway(VendorPolicyGatewayHttpTest.config(provider),u,false)) {
            g.gateway.setCatPawTransportForTests((url,body,headers,timeout,accept)-> {
                String reply=new JSONObject().put("code",0).toString();
                if(url.endsWith("/turn")) {
                    JSONArray content=new JSONArray().put(new JSONObject().put("type","text").put("text","fixture result"));
                    JSONObject message=new JSONObject().put("type","assistant").put("content",content);
                    reply=sse(new JSONObject().put("message",message).put("contextInfo",new JSONObject().put("usage",usage(4,3,1))));
                    reply+=sse(new JSONObject().put("message",message.put("finished",true)).put("contextInfo",new JSONObject().put("usage",usage(36,63,19200))))+DONE;
                }
                return new CatPawAuth.ChatResponse(200,reply.getBytes(StandardCharsets.UTF_8));
            });
            for(boolean stream:new boolean[]{false,true}) {
                String path="/v1/chat/completions";
                VendorPolicyGatewayHttpTest.Result result=VendorPolicyGatewayHttpTest.post(g,path,VendorPolicyGatewayHttpTest.body("catpaw/auto",stream));
                check(result.status==200,"CatPaw HTTP "+result.status);
                if(stream) {
                    check(result.body.contains("\"prompt_tokens\":19242") && result.body.contains("\"cached_tokens\":19200")
                        && result.body.indexOf("\"usage\"")<result.body.indexOf("[DONE]"),"CatPaw SSE usage");
                } else {
                    JSONObject actual=new JSONObject(result.body).getJSONObject("usage");
                    check(actual.getInt("prompt_tokens")==19242 && actual.getInt("completion_tokens")==63
                        && actual.getInt("total_tokens")==19305 && actual.getJSONObject("prompt_tokens_details").getInt("cache_write_tokens")==6,"CatPaw JSON usage");
                }
            }
        }
        int recorded=0;
        try(java.util.stream.Stream<java.nio.file.Path> files=Files.list(ledger.resolve("usage"))) {
            for(java.nio.file.Path file:(Iterable<java.nio.file.Path>)files.filter(f->f.getFileName().toString().matches("ledger-[0-9]{6}[.]jsonl"))::iterator) {
                for(String line:Files.readAllLines(file,StandardCharsets.UTF_8)) {
                    JSONObject row=new JSONObject(line);
                    if("catpaw".equals(row.optString("prov")) && row.optInt("in")==19242
                            && row.optInt("out")==63 && row.optInt("cr")==19200 && row.optInt("cw")==6)recorded++;
                }
            }
        }
        check(recorded==2,"CatPaw JSON and SSE persist native token/cache counts, matched "+recorded);
        JSONObject a=CatPawUsage.fromFrame(new JSONObject().put("contextInfo",usage(1,2,3)));
        JSONObject b=CatPawUsage.fromFrame(new JSONObject().put("contextInfo",usage(4,5,6)));
        check(CatPawUsage.bothTurns(a,b).getInt("prompt_tokens")==26,"two distinct paid turns sum once");
        check(CatPawUsage.bothTurns(a,null)==null,"missing second turn is never booked as a complete total");
    }

    private static JSONObject choice(JSONObject delta,String finish) {
        return new JSONObject().put("id","fixture-chunk").put("model","model").put("created",1)
            .put("choices",new JSONArray().put(new JSONObject().put("index",0).put("delta",delta)
                .put("finish_reason",finish==null?JSONObject.NULL:finish)));
    }

    private static JSONArray calls() {
        JSONObject function=new JSONObject().put("name","lookup").put("arguments","{}");
        return new JSONArray().put(new JSONObject().put("index",0).put("id","fixture_call").put("type","function").put("function",function));
    }

    private static JSONArray tools() {
        return new JSONArray().put(new JSONObject().put("type","function").put("function",new JSONObject().put("name","lookup")
            .put("parameters",new JSONObject().put("type","object").put("properties",new JSONObject()))));
    }

    private static void workBuddy(String site) throws Exception {
        JSONObject reasoning=new JSONObject().put("reasoning_detail",new JSONObject().put("text","signed reasoning"));
        JSONObject signed=new JSONObject().put("reasoning_detail",new JSONObject().put("content_signature","opaque-fixture-signature"));
        String emitted=sse(choice(new JSONObject().put("role","assistant").put("reasoning_content","signed reasoning")
                .put("extra_fields",reasoning).put("tool_calls",calls()),null))
            +sse(choice(new JSONObject(),"tool_calls"))+sse(choice(new JSONObject().put("extra_fields",signed),null))+DONE;
        JSONObject provider=VendorPolicyGatewayHttpTest.provider(site,"openai",site.equals("workbuddy")?"https://copilot.tencent.com/v2":"https://www.workbuddy.ai/v2","model");
        try(VendorPolicyGatewayHttpTest.Upstream u=new VendorPolicyGatewayHttpTest.Upstream((req,n)->new VendorPolicyGatewayHttpTest.Reply(200,"text/event-stream",emitted));
            VendorPolicyGatewayHttpTest.Gateway g=new VendorPolicyGatewayHttpTest.Gateway(VendorPolicyGatewayHttpTest.config(provider),u,false)) {
            String path="/v1/chat/completions";
            JSONObject first=VendorPolicyGatewayHttpTest.body(site+"/model",true).put("tools",tools());
            VendorPolicyGatewayHttpTest.Result initial=VendorPolicyGatewayHttpTest.post(g,path,first,"signed-chat");
            check(initial.status==200,"signed initial turn "+site+" returned "+initial.status+" "+initial.body);
            JSONArray history=new JSONArray(first.getJSONArray("messages").toString());
            JSONArray previousCalls=calls();previousCalls.getJSONObject(0).remove("index");
            history.put(new JSONObject().put("role","assistant").put("content",JSONObject.NULL).put("tool_calls",previousCalls));
            history.put(new JSONObject().put("role","tool").put("tool_call_id","fixture_call").put("content","result"));
            JSONObject follow=new JSONObject(first.toString()).put("messages",history);
            check(VendorPolicyGatewayHttpTest.post(g,path,follow,"other-chat").status==200,"isolated turn returned");
            check(!u.requests.get(1).body.toString().contains("opaque-fixture-signature"),"signature does not cross conversations");
            check(VendorPolicyGatewayHttpTest.post(g,path,follow,"signed-chat").status==200,"same conversation returned");
            JSONArray sentMessages=u.requests.get(2).body.getJSONArray("messages");
            JSONObject sent=sentMessages.getJSONObject(sentMessages.length()-2);
            JSONObject detail=sent.getJSONObject("extra_fields").getJSONObject("reasoning_detail");
            check("opaque-fixture-signature".equals(detail.getString("content_signature")) && "signed reasoning".equals(detail.getString("text")),"signed fields merged and replayed");
            check(u.requests.size()==3,"one send per WorkBuddy request");
        }
    }

    private static void raccoon() {
        JSONObject catalog=new JSONObject().put("model-p",new JSONObject().put("params",new JSONObject().put("raccoon_thinking",
            new JSONObject().put("display_levels",new JSONArray().put(new JSONObject().put("value","level_1"))
                .put(new JSONObject().put("value","level_3")).put(new JSONObject().put("value","level_5"))))));
        JSONObject body=new JSONObject().put("reasoning_effort","low");
        RaccoonThinking.apply(body,catalog,"model");
        check("level_3".equals(body.optString("raccoon_thinking_level"))&&!body.has("reasoning_effort"),"Raccoon missing level uses next supported level");
        RaccoonThinking.apply(body.put("reasoning_effort","none"),catalog,"model-p");
        check(!body.has("raccoon_thinking_level")&&!body.has("reasoning_effort"),"Raccoon none leaves native default");
        RaccoonThinking.apply(body.put("reasoning_effort","low"),catalog,"unknown");
        check("low".equals(body.optString("reasoning_effort")),"missing catalog keeps existing payload");
    }

    private static void settlement() {
        TraeSettlement state=new TraeSettlement();
        try(RequestContext ctx=new RequestContext("bill",NetworkPolicy.capture(),5000);
            TraeSettlement.Turn turn=state.begin("late")) {
            int[] calls={0};
            JSONObject usage=new JSONObject().put("prompt_tokens",100).put("completion_tokens",20);
            JSONObject result=turn.settle(usage,ctx,ms->{
                check(ms>0 && ms<=1500,"bounded bill lookup");
                if(++calls[0]==1)return null;
                return new TraeSettlement.Reading(100,calls[0]==2?0:20,60,new BigDecimal("0.3"));
            });
            check(calls[0]==3 && CacheUsage.read(result)==60,"delayed partial bill reconciles");
        }
        try(RequestContext ctx=new RequestContext("bill",NetworkPolicy.capture(),5000);
            TraeSettlement.Turn turn=state.begin("cancel")) {
            int[] calls={0};
            JSONObject usage=new JSONObject().put("prompt_tokens",100).put("completion_tokens",20);
            check(turn.settle(usage,ctx,ms->{calls[0]++;ctx.cancel("stop");return null;})==usage && calls[0]==1,"cancel stops polling");
        }
        JSONObject u=new JSONObject().put("prompt_tokens",100).put("completion_tokens",20).put("magpie_cache_unknown",true);
        try(TraeSettlement.Turn t=state.begin("acct/session")) {
            JSONObject v=t.finish(u,()->new TraeSettlement.Reading(100,20,70,new BigDecimal("0.25")));
            check(CacheUsage.read(v)==70 && !v.has("magpie_cache_unknown"),"first exact settlement fills cache");
        }
        try(TraeSettlement.Turn t=state.begin("acct/session")) {
            JSONObject v=t.finish(u,()->new TraeSettlement.Reading(200,40,160,new BigDecimal("0.40")));
            check(CacheUsage.read(v)==90 && new BigDecimal("0.15").equals(v.opt("credits")),"only current turn delta included");
        }
        try(TraeSettlement.Turn t=state.begin("acct/session")) {
            check(t.finish(u,()->null)==u,"unsettled turn leaves usage untouched");
        }
        try(TraeSettlement.Turn t=state.begin("acct/session")) {
            check(t.finish(u,()->{throw new AssertionError("late previous charge must not be read as current");})==u,"ambiguous session is not reconciled");
        }
        try(TraeSettlement.Turn a=state.begin("same"); TraeSettlement.Turn b=state.begin("same")) {
            check(a.finish(u,()->{throw new AssertionError("overlap");})==u && b.finish(u,()->null)==u,"overlap skips settlement");
        }
    }

    public static void main(String[] args) throws Exception {
        java.nio.file.Path ledger=Files.createTempDirectory("provider-november-ledger");
        UsageLedger.init(ledger.toFile());
        catPaw(ledger); workBuddy("workbuddy"); workBuddy("workbuddy-ai"); raccoon(); settlement();
        System.out.println("ProviderNovemberUpdatesHttpTest OK");
    }
}
