package com.gaeul.allin;

import fi.iki.elonen.AllInTrackedResponse;
import java.io.*;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.gaeul.allin.json.JSONObject;
import com.gaeul.allin.json.JSONTokener;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** One native request's terminal accounting and response-body ownership; never buffers a whole stream. */
final class NativeResponseLifecycle {
    private static final Pattern SSE_DATA_TYPE = Pattern.compile(
            "^\\{\\s*(?:\"sequence_number\"\\s*:\\s*\\d+\\s*,\\s*)?\"type\"\\s*:\\s*\"([a-z_.]+)\"");
    final UsageLedger.Row row;
    final long startedAt;
    final RequestContext context;
    private final AtomicBoolean recorded=new AtomicBoolean();
    volatile boolean handedOff,sent;

    NativeResponseLifecycle(UsageLedger.Row row,long startedAt,RequestContext context) {
        this.row=row;this.startedAt=startedAt;this.context=context;
        sent=row!=null && row.outboundAt>0;
    }
    static NativeResponseLifecycle begin(String provider,String requested,String model,String session,RequestContext context) {
        UsageLedger.Row row=new UsageLedger.Row();
        GatewayServer.attachLiveStatsTarget(row, context);
        row.requestId=context==null?UUID.randomUUID().toString():context.requestId;
        row.prov=provider;row.req=requested==null?"":requested;row.model=model==null?"":model;
        row.session=session==null?"":session;row.ep="native";row.attempt=0;row.tries=0;
        RequestDiagnostics.begin(row,context==null?null:context.diagnosticScope,context);
        RequestDiagnostics.coverTransport(row);
        return new NativeResponseLifecycle(row,System.currentTimeMillis(),context);
    }
    void account(String id) {
        if(row==null || id==null || id.length()>256)return;
        for(int i=0;i<id.length();i++)if(Character.isISOControl(id.charAt(i)))return;
        row.accountId=id;
    }
    void markSent() {
        sent=true;
        if(row!=null){row.attempt=1;row.tries++;row.outboundAt=System.currentTimeMillis();}
        RequestDiagnostics.handoff(row);
    }
    int cancelledStatus() {
        return context!=null && (context.remainingMillis()==0 || "deadline".equals(context.cancelReason()))?504:499;
    }
    boolean clientCancelled() {
        if(context==null)return false;
        String reason=context.cancelReason();
        return !reason.isEmpty() && !"finished".equals(reason) && !"deadline".equals(reason) && context.remainingMillis()>0;
    }
    void complete(int status,String error,Boolean delivered) {
        if(row==null || !recorded.compareAndSet(false,true))return;
        // EOF is not delivery: cancellation can arrive while the writer is still flushing.
        if(status<400 && context!=null && context.isCancelled() && !"finished".equals(context.cancelReason())) {
            status=cancelledStatus();error="Native request cancelled before final delivery";delivered=false;
            context.affinitySemantic.set(false);
        }
        row.status=status;row.err=error==null?"":error;row.ms=Math.max(0,System.currentTimeMillis()-startedAt);
        row.terminal=true;
        boolean ok=status>=200 && status<300 && row.err.isEmpty();
        String failure=status==499?"cancelled":status==504?"deadline":sent?"unknown_execution":"admission";
        if(!ok) {
            row.failureKind=failure;
            if(status==499 && (row.failureReason==null || row.failureReason.isEmpty())) row.failureReason="downstream_cancelled";
            else if(status==504 && (row.failureReason==null || row.failureReason.isEmpty())) row.failureReason="read_timeout";
            else if("Native downstream write failed or cancelled".equals(row.err) && (row.failureReason==null || row.failureReason.isEmpty())) {
                row.failurePhase="downstream_delivery";
                row.transportKind="downstream";
                row.failureReason="downstream_write_failed";
            }
        }
        if(row.bridgeStatus==null || row.bridgeStatus.isEmpty()) row.bridgeStatus=ok?"native":"upstream_aborted";
        if(row.deliveryStatus==null || row.deliveryStatus.isEmpty()) {
            row.deliveryStatus=!ok?(status==499||status==504?"cancelled":"failed")
                    :(Boolean.TRUE.equals(delivered)?"delivered":(Boolean.FALSE.equals(delivered)?"failed":"unknown"));
        }
        RequestDiagnostics.outcome(row,ok,!sent,failure,false);
        if(delivered!=null)RequestDiagnostics.nativeCompletion(row,delivered && ok);
        GatewayServer.logGatewayOutcomeSummary(row);
        RequestDiagnostics.freeze(row);UsageLedger.record(row);
    }
    InputStream wrap(InputStream source,HttpURLConnection connection,int status) {
        // ByteArrayInputStream has an exact remaining length, unlike a network InputStream.
        long length=source instanceof ByteArrayInputStream?((ByteArrayInputStream)source).available():-1;
        handedOff=true;
        return new Body(source,connection,status,length,null);
    }

    InputStream wrapSse(InputStream source, HttpURLConnection connection, IntConsumer overloadObserved) {
        handedOff = true;
        return new Body(source, connection, 200, -1, overloadObserved);
    }

    private final class Body extends FilterInputStream implements AllInTrackedResponse.WriteCompletion {
        final HttpURLConnection connection;final long expectedLength;
        final AtomicBoolean released=new AtomicBoolean(),closed=new AtomicBoolean();
        volatile boolean writeStarted,writeFinished,eof,failed;
        volatile int status;volatile String error="";long count;
        final IntConsumer overloadObserved;
        final byte[] sseFrame;
        private final StreamLoopGuard toolGuard = new StreamLoopGuard();
        private java.io.ByteArrayOutputStream largeArgumentFrame;
        private boolean argumentFrameTooLarge;
        int sseLength;
        boolean sseOverflow, sseLineStarted, ssePreviousCr, unresolvedOversize;
        Body(InputStream source,HttpURLConnection connection,int status,long length,IntConsumer overloadObserved){
            super(source);this.connection=connection;this.status=status;expectedLength=length;
            this.overloadObserved=overloadObserved;
            sseFrame=overloadObserved==null?null:new byte[8192];
        }
        boolean completeRead(){return eof || (expectedLength>=0 && count>=expectedLength);}
        void release(){
            if(!released.compareAndSet(false,true))return;
            // Disconnect first: close on a buffered reader alone can wait behind a blocked read.
            try{if(connection!=null)connection.disconnect();}catch(Throwable ignored){}
            finally{if(context!=null && connection!=null)context.detach(connection);try{in.close();}catch(IOException ignored){}}
        }
        void fail(int code,String message){if(!failed){failed=true;status=code;error=message;}}
        void finish(Boolean delivered){complete(status,status>=400 && error.isEmpty()?"Native upstream request rejected":error,delivered);}
        void beforeRead()throws IOException{if(closed.get())throw new IOException("Native response closed");if(context!=null)context.check();}
        /** Observe terminal events using a bounded prefix while forwarding the original bytes. */
        void tap(int value) throws IOException {
            if (sseFrame == null || failed || value < 0) return;
            if (value == '\n' && ssePreviousCr) { ssePreviousCr = false; return; }
            ssePreviousCr = value == '\r';
            if (ssePreviousCr || value == '\n') {
                if (!sseLineStarted) {
                    if (sseLength > 0) {
                        inspectToolArguments();
                        inspectSseFrame();
                    }
                    largeArgumentFrame = null;
                    argumentFrameTooLarge = false;
                    sseLength = 0;
                    sseOverflow = false;
                    return;
                }
                value = '\n';
                sseLineStarted = false;
            } else sseLineStarted = true;
            if (sseLength < sseFrame.length) sseFrame[sseLength++] = (byte)value;
            else {
                // JSON members are unordered. The delta can fill the entire prefix before type appears.
                if (!sseOverflow && (argumentMarker(sseFrame, sseLength)
                        || new String(sseFrame, 0, sseLength, StandardCharsets.UTF_8).contains("\"delta\""))) {
                    largeArgumentFrame = new java.io.ByteArrayOutputStream(16384);
                    largeArgumentFrame.write(sseFrame, 0, sseLength);
                }
                sseOverflow = true;
                if (largeArgumentFrame != null) {
                    if (largeArgumentFrame.size() < BoundedSseReader.MAX_EVENT_CHARS * 4L) largeArgumentFrame.write(value);
                    else {
                        largeArgumentFrame = null;
                        argumentFrameTooLarge = true;
                    }
                }
            }
        }
        // Keep the existing 8 KiB diagnostic window independent of argument parsing.
        private boolean argumentMarker(byte[] bytes, int length) {
            String prefix = new String(bytes, 0, length, StandardCharsets.UTF_8);
            return prefix.contains("response.function_call_arguments.delta")
                    || prefix.contains("response.custom_tool_call_input.delta");
        }

        private void inspectToolArguments() throws IOException {
            if (argumentFrameTooLarge && argumentMarker(sseFrame, sseLength))
                throw new IOException("Codex tool argument event exceeds the SSE event budget");
            if (largeArgumentFrame == null && (sseOverflow || !argumentMarker(sseFrame, sseLength))) return;
            String raw = largeArgumentFrame == null ? new String(sseFrame, 0, sseLength, StandardCharsets.UTF_8)
                    : largeArgumentFrame.toString("UTF-8");
            if (!raw.contains("response.function_call_arguments.delta")
                    && !raw.contains("response.custom_tool_call_input.delta")) return;
            StringBuilder data = new StringBuilder();
            String eventName = "";
            for (String line : raw.split("\n")) {
                if (line.startsWith("event:")) eventName = line.substring(6).trim();
                if (!line.startsWith("data:")) continue;
                if (data.length() > 0) data.append('\n');
                data.append(line.substring(5).trim());
            }
            JSONObject event;
            try { event = new JSONObject(data.toString()); }
            catch (RuntimeException invalid) { return; }
            if (!event.has("type")) event.put("type", eventName);
            StreamLoopGuard.Trip trip = toolGuard.responseArguments(event);
            if (trip != null) throw new IOException(trip.diagnosticMessage());
        }

        void inspectSseFrame() {
            // Most frames are deltas. Decode UTF-8/JSON only if an error marker is present.
            boolean marker = false;
            for (int i = 0; i + 4 < sseLength; i++) {
                if (sseFrame[i]=='e' && sseFrame[i+1]=='r' && sseFrame[i+2]=='r'
                        && sseFrame[i+3]=='o' && sseFrame[i+4]=='r') { marker=true; break; }
            }
            if (!marker && !sseOverflow && !unresolvedOversize) return;
            String eventType = "";
            StringBuilder data = new StringBuilder();
            for (String line : new String(sseFrame,0,sseLength,StandardCharsets.UTF_8).split("\n")) {
                if (line.startsWith("event:")) eventType = line.substring(6).trim();
                if (!line.startsWith("data:")) continue;
                if (data.length() > 0) data.append('\n');
                data.append(line.substring(5).trim());
            }
            if (sseOverflow || unresolvedOversize) {
                if (eventType.isEmpty() || "message".equals(eventType)) {
                    Matcher type = SSE_DATA_TYPE.matcher(data);
                    if (type.find()) eventType = type.group(1);
                }
                if ("response.completed".equals(eventType) || "response.incomplete".equals(eventType))
                    unresolvedOversize = false;
                if (sseOverflow) {
                    if ("response.failed".equals(eventType) || "error".equals(eventType))
                        oversizedSseFailure();
                    else if (!eventType.startsWith("response."))
                        unresolvedOversize = true;
                    return;
                }
            }
            if (!marker || data.length() == 0) return;
            try {
                JSONTokener json = new JSONTokener(data.toString());
                Object parsed = json.nextValue();
                if (!(parsed instanceof JSONObject) || json.nextClean() != 0) return;
                JSONObject detail=StreamFailureStatus.detail((JSONObject)parsed);
                if (detail == null) return;
                int result=StreamFailureStatus.rateLimited(detail)?429:CodexOverloadCooldown.streamOverloadStatus(detail);
                if (result == 0) return;
                if (row != null) {
                    row.failurePhase="read_response_body"; row.transportKind="http_rejection";
                    row.failureReason="upstream_explicit_error";
                    row.upstreamErrorCode=result==429?"rate_limit_error":"server_is_overloaded";
                    row.sseTerminal=Boolean.FALSE;
                }
                fail(result, result==429?"Native upstream rate limited":"Codex upstream overloaded");
                if (result == 503 || result == 529) overloadObserved.accept(result);
            } catch (Exception ignored) { /* diagnostics do not interfere with native wire delivery */ }
        }
        void oversizedSseFailure() {
            if (row != null) {
                row.failurePhase="read_response_body";
                row.transportKind="upstream_sse";
                row.failureReason="oversized_sse_terminal";
                row.sseTerminal=Boolean.FALSE;
            }
            fail(502, "Native SSE result could not be verified within the diagnostic limit");
        }
        int observed(int n){
            if(n<0){
                if(!failed && (unresolvedOversize || sseOverflow)) oversizedSseFailure();
                eof=true;release();if(!writeStarted)finish(null);
            } else count+=n;
            return n;
        }
        IOException readFailed(IOException failure){
            if (row != null) GatewayServer.recordStreamThrowable(row, failure, clientCancelled());
            fail(clientCancelled()?499:context!=null && context.remainingMillis()==0?504:502,"Native response interrupted or incomplete");
            release();if(!writeStarted)finish(null);return failure;
        }
        @Override public int read()throws IOException{
            try{beforeRead();int n=in.read();tap(n);observed(n<0?-1:1);return n;}catch(IOException e){throw readFailed(e);}
        }
        @Override public int read(byte[] b,int off,int len)throws IOException{
            if(b==null)throw new NullPointerException();if(off<0||len<0||off>b.length-len)throw new IndexOutOfBoundsException();if(len==0)return 0;
            try{
                beforeRead();int n=in.read(b,off,len);
                if(sseFrame!=null)for(int i=0;i<n && !failed;i++)tap(b[off+i]&255);
                return observed(n);
            }catch(IOException e){throw readFailed(e);}
        }
        @Override public void onWriteStart(){writeStarted=true;}
        @Override public void onWriteComplete(boolean success){
            writeFinished=true;
            if(!success)fail(cancelledStatus(),"Native downstream write failed or cancelled");
            else if(!completeRead())fail(502,"Native response incomplete");
            finish(success && completeRead() && !failed);release();
        }
        @Override public void close(){
            if(!closed.compareAndSet(false,true))return;
            if(!completeRead())fail(cancelledStatus(),"Native response cancelled before completion");
            release();if(!writeStarted || writeFinished)finish(completeRead() && !failed?null:Boolean.FALSE);
        }
    }
}
