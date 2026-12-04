package com.pilipala.marcomovie;

import java.io.*;
import java.net.*;
import java.util.*;
import org.json.*;

/** Synthetic responses only: exercises the actual transport, never opens a socket. */
public final class GithubUpdateTransportChecks {
    static int checks;
    static final String FEED = UpdatePolicy.feeds("stable", false)[0];
    static final String APK = UpdatePolicy.downloads("0.6.4")[0];
    static final String SHA = String.join("", Collections.nCopies(64, "a"));
    static final GithubUpdateTransport.Decoder DECODER = value -> Base64.getDecoder().decode(value);
    static void check(boolean ok, String name) { if (!ok) throw new AssertionError(name); checks++; }
    interface Work { void run() throws Exception; }
    static void rejects(String name, Work work) throws Exception {
        try { work.run(); } catch (Exception expected) { checks++; return; }
        throw new AssertionError(name);
    }
    static final class Owner implements GithubUpdateTransport.Control {
        boolean cancel, cancelOnOpen;
        HttpURLConnection active;
        public boolean cancelled() { return cancel; }
        public void opened(HttpURLConnection c) { active = c; if (cancelOnOpen) cancel = true; }
        public void closed(HttpURLConnection c) { if (active == c) active = null; }
    }
    static final class Fake extends HttpURLConnection {
        final String address;
        int status = 200, length;
        byte[] body;
        boolean closed, statusCalled;
        IOException failure;
        InputStream input;
        Owner owner;
        final Map<String,String> headers = new HashMap<>(), sent = new HashMap<>();
        Fake(String address, byte[] body) throws Exception {
            super(new URL(address)); this.address = address; this.body = body; length = body.length;
        }
        Fake(String address, JSONObject json) throws Exception { this(address, json.toString().getBytes("UTF-8")); }
        public void connect() {}
        public void disconnect() { closed = true; }
        public boolean usingProxy() { return false; }
        public void setRequestProperty(String key, String value) { sent.put(key, value); }
        public int getResponseCode() throws IOException {
            statusCalled = true;
            if (owner != null) check(owner.active == this, "connection owned before response headers");
            if (failure != null) throw failure;
            return status;
        }
        public int getContentLength() { return length; }
        public String getHeaderField(String key) { return headers.get(key); }
        public InputStream getInputStream() { return input == null ? new ByteArrayInputStream(body) : input; }
    }
    static final class Calls implements GithubUpdateTransport.Opener {
        final List<Fake> expected = new ArrayList<>(), made = new ArrayList<>();
        Calls(Fake... responses) { expected.addAll(Arrays.asList(responses)); }
        public HttpURLConnection open(String address) {
            if (made.size() >= expected.size()) throw new AssertionError("unexpected extra request");
            Fake response = expected.get(made.size());
            check(address.equals(response.address), "bounded exact request route"); made.add(response); return response;
        }
        GithubUpdateTransport transport(Owner owner) { return new GithubUpdateTransport(this, DECODER, owner); }
    }
    static JSONObject contents(byte[] body) throws Exception {
        return new JSONObject().put("type", "file").put("path", "updates/android-tv.json")
                .put("name", "android-tv.json").put("encoding", "base64").put("size", body.length)
                .put("content", Base64.getMimeEncoder().encodeToString(body));
    }
    static JSONObject release() throws Exception {
        return new JSONObject().put("tag_name", "android-tv-v0.6.4").put("draft", false).put("prerelease", false)
                .put("assets", new JSONArray().put(new JSONObject().put("id", 123).put("name", "Movie-0.6.4-android-tv.apk")
                        .put("browser_download_url", APK).put("state", "uploaded").put("size", 100).put("digest", "sha256:" + SHA)));
    }
    static JSONObject copy(JSONObject value) throws Exception { return new JSONObject(value.toString()); }
    static byte[] body(HttpURLConnection c) throws Exception {
        try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] bytes = new byte[32]; for (int n; (n = in.read(bytes)) != -1;) out.write(bytes,0,n); return out.toByteArray();
        } finally { c.disconnect(); }
    }
    public static void main(String[] args) throws Exception {
        byte[] payload = "synthetic public feed".getBytes("UTF-8");
        Fake raw = new Fake(FEED, payload); Calls calls = new Calls(raw); HttpURLConnection result = calls.transport(null).open(FEED,0);
        check(Arrays.equals(payload, body(result)) && calls.made.size()==1 && raw.closed, "direct success stays direct");
        for (int kind=0;kind<4;kind++) {
            raw = new Fake(FEED,payload);
            if (kind==0) raw.failure=new SocketTimeoutException("synthetic connect timeout");
            if (kind==1) raw.status=503;
            if (kind==2) raw.input=new InputStream(){public int read()throws IOException{throw new SocketTimeoutException("synthetic body timeout");}};
            if (kind==3) raw.length=payload.length+1;
            Fake api=new Fake(UpdatePolicy.contentApi(FEED),contents(payload));calls=new Calls(raw,api);
            result=calls.transport(null).open(FEED,0);
            check("github-api".equals(result.getHeaderField("X-Movie-Update-Source")),"API fallback source retained");
            check(Arrays.equals(payload,body(result))&&raw.closed&&api.closed&&calls.made.size()==2,"bounded network/body failure fallback");
            check("application/vnd.github.object+json".equals(api.sent.get("Accept")),"contents object media type");
        }
        for(int status:new int[]{401,403,404,429}) {
            Fake denied=new Fake(FEED,payload);denied.status=status;Calls one=new Calls(denied);
            rejects("denial/rate-limit is not bypassed",()->one.transport(null).open(FEED,0));check(one.made.size()==1&&denied.closed,"no API after denial");
        }
        Fake oversized=new Fake(FEED,payload);oversized.length=GithubUpdateTransport.MAX_FEED+1;Calls one=new Calls(oversized);
        rejects("oversize does not become API fallback",()->one.transport(null).open(FEED,0));check(one.made.size()==1,"bounded raw response");
        JSONObject valid=contents(payload);
        String[] keys={"type","path","name","encoding","size","size","content","content","content"};
        Object[] bad={"dir","updates/android-mobile.json","other.json","none",0,GithubUpdateTransport.MAX_FEED+1,"!bad","abc",String.join("",Collections.nCopies(65537,"A"))};
        for(int i=0;i<keys.length;i++){JSONObject x=copy(valid).put(keys[i],bad[i]);rejects("bad contents rejected",()->GithubUpdateTransport.decodeContent(x,FEED,DECODER));}
        rejects("decoder length mismatch",()->GithubUpdateTransport.decodeContent(valid,FEED,value->new byte[1]));
        rejects("foreign contents feed rejected",()->GithubUpdateTransport.decodeContent(valid,FEED.replace("xxing7788","other"),DECODER));
        for(boolean mobile:new boolean[]{false,true}) for(String channel:new String[]{"stable","preview"}) {
            String feed=UpdatePolicy.feeds(channel,mobile)[0];check(UpdatePolicy.transferUrl(UpdatePolicy.contentApi(feed)),"only own edition/channel contents API");
        }
        for(String badUrl:new String[]{UpdatePolicy.API+"contents/updates/other.json?ref=main",UpdatePolicy.contentApi(FEED)+"&x=1",UpdatePolicy.contentApi(FEED).replace("ref=main","ref=other"),UpdatePolicy.API+"releases/assets/0",UpdatePolicy.API+"releases/assets/9999999999999999999",UpdatePolicy.API+"releases/assets/1?x=1",UpdatePolicy.API.replace("xxing7788","other")+"releases/assets/1",UpdatePolicy.API+"releases/tags/../../evil",UpdatePolicy.API.replace("https:","http:")+"releases/assets/1"})check(!UpdatePolicy.transferUrl(badUrl),"unapproved API route rejected");
        check(GithubUpdateTransport.assetUrl(release(),APK,100,SHA).equals(UpdatePolicy.assetApi(123)),"same expected artifact resolves");
        JSONObject missingDigest=release();missingDigest.getJSONArray("assets").getJSONObject(0).remove("digest");
        check(GithubUpdateTransport.assetUrl(missingDigest,APK,100,SHA).equals(UpdatePolicy.assetApi(123)),"optional API digest does not replace final APK hash/signature gate");
        for(int mode=0;mode<11;mode++){
            JSONObject x=release(),asset=x.getJSONArray("assets").getJSONObject(0);
            switch(mode){case 0:x.put("draft",true);break;case 1:x.put("prerelease",true);break;case 2:x.put("tag_name","android-mobile-v0.6.4");break;case 3:asset.put("state","new");break;case 4:asset.put("size",99);break;case 5:asset.put("digest","sha256:"+String.join("",Collections.nCopies(64,"b")));break;case 6:asset.put("browser_download_url",APK.replace("xxing7788","other"));break;case 7:asset.put("id",0);break;case 8:asset.put("name","Movie-0.6.4-android-mobile.apk");break;case 9:x.getJSONArray("assets").put(copy(asset));break;case 10:x.put("assets",new JSONArray());break;}
            rejects("wrong/duplicate/missing asset rejected",()->GithubUpdateTransport.assetUrl(x,APK,100,SHA));
        }
        String pre=APK.replace("-v0.6.4/","-v0.6.4-preview/");JSONObject preRelease=release().put("tag_name","android-tv-v0.6.4-preview").put("prerelease",true);preRelease.getJSONArray("assets").getJSONObject(0).put("browser_download_url",pre);
        check(GithubUpdateTransport.assetUrl(preRelease,pre,100,SHA).equals(UpdatePolicy.assetApi(123)),"preview actual tag retained");
        check(!UpdatePolicy.artifactRoute(UpdatePolicy.downloads("0.6.4-preview")[0]).preview,"version suffix not confused with channel tag suffix");
        for(String malformed:new String[]{UpdatePolicy.RELEASES+"a.apk",UpdatePolicy.RELEASES+"tag/Movie-android-tv.apk",APK.replace("xxing7788","other"),APK+"?x=1"})rejects("malformed canonical rejected",()->UpdatePolicy.artifactRoute(malformed));
        Owner owner=new Owner();Fake meta=new Fake(UpdatePolicy.releaseApi(APK),release());meta.owner=owner;
        Fake binary=new Fake(UpdatePolicy.assetApi(123),new byte[0]);binary.status=302;binary.headers.put("Location","https://release-assets.githubusercontent.com/synthetic?signature=not-secret");binary.owner=owner;
        Fake cdn=new Fake("https://release-assets.githubusercontent.com/synthetic?signature=not-secret",new byte[50]);cdn.status=206;cdn.headers.put("Content-Range","bytes 50-99/100");cdn.owner=owner;
        calls=new Calls(meta,binary,cdn);result=calls.transport(owner).openArtifactApi(APK,50,100,SHA);
        check(UpdatePolicy.resumeOffset(50,result.getResponseCode(),result.getHeaderField("Content-Range"),100)==50,"same range preserved through API redirect");
        check("bytes=50-".equals(binary.sent.get("Range"))&&"bytes=50-".equals(cdn.sent.get("Range")),"resume requested on both hops");
        check("application/octet-stream".equals(binary.sent.get("Accept"))&&!cdn.sent.containsKey("X-GitHub-Api-Version"),"binary media only at API");body(result);owner.closed(result);
        for(Fake f:calls.made)check(!f.sent.containsKey("Authorization")&&!f.sent.containsKey("Cookie")&&f.getConnectTimeout()==12000&&f.getReadTimeout()==45000&&!f.getInstanceFollowRedirects(),"no authentication, bounded strict connections");
        owner=new Owner();owner.cancel=true;Calls empty=new Calls();Owner cancelled=owner;
        rejects("cancel before any request",()->empty.transport(cancelled).open(FEED,0));check(empty.made.isEmpty(),"no request after cancellation");
        owner=new Owner();owner.cancelOnOpen=true;Fake pending=new Fake(FEED,payload);pending.owner=owner;Calls pendingCalls=new Calls(pending);Owner connecting=owner;
        rejects("cancel at connect registration",()->pendingCalls.transport(connecting).open(FEED,0));check(!pending.statusCalled&&pending.closed&&owner.active==null,"pending connection closed, no API");
        Owner reading=new Owner();Fake stream=new Fake(FEED,payload);stream.input=new InputStream(){public int read(){reading.cancel=true;return 1;}};Calls during=new Calls(stream);
        rejects("cancel during feed body",()->during.transport(reading).open(FEED,0));check(stream.closed&&reading.active==null&&during.made.size()==1,"body cancellation does not trigger fallback");
        Owner apiReading=new Owner();Fake rawTimeout=new Fake(FEED,payload);rawTimeout.failure=new SocketTimeoutException();
        Fake apiBody=new Fake(UpdatePolicy.contentApi(FEED),contents(payload));apiBody.input=new InputStream(){public int read(){apiReading.cancel=true;return 1;}};Calls apiCancel=new Calls(rawTimeout,apiBody);
        rejects("cancel during fallback metadata body",()->apiCancel.transport(apiReading).open(FEED,0));check(apiBody.closed&&apiReading.active==null&&apiCancel.made.size()==2,"API body closed without further request");
        JSONObject wrongHash=release();wrongHash.getJSONArray("assets").getJSONObject(0).put("digest","sha256:"+String.join("",Collections.nCopies(64,"b")));
        Fake wrongMeta=new Fake(UpdatePolicy.releaseApi(APK),wrongHash);Calls wrongOnly=new Calls(wrongMeta);
        rejects("API metadata rejected before any binary request",()->wrongOnly.transport(null).openArtifactApi(APK,0,100,SHA));check(wrongMeta.closed&&wrongOnly.made.size()==1,"mismatched SHA never downloaded");
        Owner interrupted=new Owner();Calls noInterruptedRequest=new Calls();Thread.currentThread().interrupt();
        try { rejects("interrupted thread cannot request API",()->noInterruptedRequest.transport(interrupted).open(FEED,0)); }
        finally { Thread.interrupted(); }
        check(noInterruptedRequest.made.isEmpty(),"thread cancellation stays offline");
        Fake redirect=new Fake(APK,new byte[0]);redirect.status=302;redirect.headers.put("Location","https://example.com/a.apk");Calls untrusted=new Calls(redirect);
        rejects("untrusted redirect fails closed",()->untrusted.transport(null).open(APK,0));check(redirect.closed&&untrusted.made.size()==1,"redirect never followed");
        System.out.println("OK "+checks+" actual GitHub transport checks; synthetic responses, no network/TV");
    }
}
