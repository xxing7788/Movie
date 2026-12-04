package com.pilipala.marcomovie;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import org.json.JSONObject;

/** RAM-only account/revision identity. No cookie/token is stored in wire headers or media URLs. */
final class GoldMediaContext implements AutoCloseable {
    static final String OPTION = "_goldCookieContext";
    final String id = UUID.randomUUID().toString();
    final String cachePartition;
    private final GoldHttpTransport transport;
    private final GoldHttpTransport.Current current;
    private final Set<Runnable> cleanup = new HashSet<>();
    private volatile boolean closed;

    GoldMediaContext(GoldHttpTransport transport, GoldHttpTransport.Current current, String cachePartition) {
        this.transport = transport; this.current = current; this.cachePartition = cachePartition;
    }
    boolean valid() { return !closed && current.allowed(); }
    void check() throws IOException { if (!valid()) throw new IOException("播放账号上下文已失效，请重新打开影片"); }
    void onClose(Runnable action) {
        synchronized (this) { if (!closed) { cleanup.add(action); return; } }
        action.run();
    }
    synchronized void offClose(Runnable action) { cleanup.remove(action); }
    @Override public void close() {
        List<Runnable> tasks;
        synchronized (this) { if (closed) return; closed = true; tasks = new ArrayList<>(cleanup); cleanup.clear(); }
        for (Runnable action : tasks) try { action.run(); } catch (RuntimeException ignored) { }
    }
    private GoldHttpTransport.Current guarded() {
        return new GoldHttpTransport.Current() {
            public boolean allowed() { return valid(); }
            public void commit(Runnable action) { current.commit(() -> { if (!closed) action.run(); }); }
        };
    }
    OkHttpClient client(OkHttpClient base, String origin) throws IOException {
        check(); return transport.scopedClient(base, HttpUrl.get(origin), guarded());
    }
    static final class Headers extends AbstractMap<String,String> {
        final GoldMediaContext context;
        final Map<String,String> values;
        Headers(Map<String,String> source, GoldMediaContext context) { this(source, context, false); }
        Headers(Map<String,String> source, GoldMediaContext context, boolean immutable) {
            Map<String,String> copy = new LinkedHashMap<>(source);
            values = immutable ? Collections.unmodifiableMap(copy) : copy; this.context = context;
        }
        @Override public Set<Entry<String,String>> entrySet() { return values.entrySet(); }
        @Override public String put(String key, String value) { return values.put(key, value); }
    }
    static GoldMediaContext fromHeaders(Map<String,String> headers) {
        return headers instanceof Headers ? ((Headers) headers).context : null;
    }
    static Map<String,String> copyHeaders(Map<String,String> values) {
        GoldMediaContext context = fromHeaders(values);
        return context == null ? new LinkedHashMap<>(values) : new Headers(values, context);
    }
    static Map<String,String> immutableHeaders(Map<String,String> values) {
        GoldMediaContext context = fromHeaders(values);
        return context == null ? Collections.unmodifiableMap(new LinkedHashMap<>(values)) : new Headers(values, context, true);
    }
    static Map<String,String> bindHeaders(Map<String,String> values, JSONObject options) throws IOException {
        String id = options == null ? "" : options.optString(OPTION);
        return id.isEmpty() ? values : new Headers(values, GoldEngine.mediaContext(id));
    }
    static HttpURLConnection open(String address, Map<String,String> headers) throws IOException {
        GoldMediaContext context = fromHeaders(headers);
        return context == null ? (HttpURLConnection) new URL(address).openConnection() : context.new Connection(new URL(address));
    }

    /** Adapts the existing streaming/range pipeline, not a full-body/media buffering proxy. */
    private final class Connection extends HttpURLConnection {
        final RequestScope scope = new RequestScope();
        final RequestScope parent = RequestScope.current();
        final Map<String,String> request = new LinkedHashMap<>();
        final AtomicBoolean disconnected = new AtomicBoolean();
        volatile GoldHttpTransport.Reply reply;
        final Runnable cancel = this::disconnect;
        Connection(URL url) throws IOException {
            super(url); check(); onClose(cancel);
            if (parent != null) { parent.cancelListeners.add(cancel); if (parent.cancelled) disconnect(); }
        }
        @Override public void setRequestProperty(String key, String value) { if (connected) throw new IllegalStateException("Connected"); request.put(key, value); }
        @Override public String getRequestProperty(String key) { return request.get(key); }
        @Override public void setReadTimeout(int milliseconds) {
            super.setReadTimeout(milliseconds); GoldHttpTransport.Reply response = reply;
            if (response != null) response.readTimeout(milliseconds);
        }
        @Override public void connect() throws IOException {
            if (reply != null) return;
            check(); if (disconnected.get()) throw new InterruptedIOException("Media request cancelled");
            try {
                GoldHttpTransport.Reply response = scope.call(() -> transport.execute(url.toString(), method, null, request,
                        guarded(), getConnectTimeout(), getReadTimeout(), getInstanceFollowRedirects()));
                reply = response; connected = true; url = new URL(response.url());
                if (disconnected.get()) { response.close(); throw new InterruptedIOException("Media request cancelled"); }
            } catch (IOException failure) { disconnect(); throw failure; }
            catch (Exception failure) { disconnect(); throw new IOException("Media request failed", failure); }
        }
        @Override public int getResponseCode() throws IOException { connect(); return reply.code(); }
        @Override public String getHeaderField(String name) { try { connect(); return reply.header(name); } catch (IOException failure) { return null; } }
        @Override public Map<String,List<String>> getHeaderFields() { try { connect(); return reply.headers(); } catch (IOException failure) { return Collections.emptyMap(); } }
        @Override public InputStream getInputStream() throws IOException {
            connect(); if (reply.code() >= 400) throw new IOException("Media HTTP " + reply.code()); return reply.body();
        }
        @Override public InputStream getErrorStream() { try { connect(); return reply.body(); } catch (IOException failure) { return null; } }
        @Override public void disconnect() {
            if (!disconnected.compareAndSet(false, true)) return;
            if (parent != null) parent.cancelListeners.remove(cancel);
            offClose(cancel); scope.cancel(); GoldHttpTransport.Reply response = reply; if (response != null) response.close();
        }
        @Override public boolean usingProxy() { return false; }
    }
}
