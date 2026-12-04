package com.pilipala.marcomovie;

import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import okhttp3.*;

/** Gold-only cookie/redirect transport. Never installs or changes the process CookieHandler. */
final class GoldHttpTransport {
    interface Current {
        boolean allowed();
        default void commit(Runnable action) { if (allowed()) action.run(); }
    }
    private static final ConnectionPool POOL = new ConnectionPool(2, 30, TimeUnit.SECONDS);
    private final CookieStore cookies = new CookieStore();
    private final OkHttpClient client = new OkHttpClient.Builder().connectionPool(POOL)
            .retryOnConnectionFailure(false).followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS).readTimeout(16, TimeUnit.SECONDS).build();

    Reply execute(String address, String method, String body, Map<String,String> headers, Current current)
            throws IOException {
        return execute(address, method, body, headers, current, 12000, 16000, true);
    }

    OkHttpClient scopedClient(OkHttpClient base, HttpUrl origin, Current current) {
        CookieJar scoped = new CookieJar() {
            public List<Cookie> loadForRequest(HttpUrl url) { return current.allowed() ? cookies.load(url) : Collections.emptyList(); }
            public void saveFromResponse(HttpUrl url, List<Cookie> values) { current.commit(() -> cookies.save(values)); }
        };
        return base.newBuilder().cookieJar(scoped).addNetworkInterceptor(chain -> {
            RequestScope.checkCurrent();
            if (!current.allowed()) throw new InterruptedIOException("账号上下文已变化，请重新打开片源");
            Request request = chain.request(); HttpUrl target = request.url();
            if (!origin.scheme().equals(target.scheme()) || !origin.host().equals(target.host()) || origin.port() != target.port())
                request = request.newBuilder().removeHeader("authorization").removeHeader("deviceId").build();
            return chain.proceed(request);
        }).build();
    }

    Reply execute(String address, String method, String body, Map<String,String> headers, Current current,
            int connectMs, int readMs, boolean redirects) throws IOException {
        RequestScope.checkCurrent();
        if (!current.allowed()) throw new InterruptedIOException("账号上下文已变化，请重新打开片源");
        HttpUrl origin = HttpUrl.get(address);
        OkHttpClient requestClient = scopedClient(client, origin, current).newBuilder()
                .connectTimeout(connectMs, TimeUnit.MILLISECONDS).readTimeout(readMs, TimeUnit.MILLISECONDS)
                .followRedirects(redirects && ("GET".equals(method) || "HEAD".equals(method))).build();
        RequestBody payload = body == null ? null : RequestBody.create(MediaType.parse("application/json;charset=UTF-8"), body);
        if (payload == null && ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)))
            payload = RequestBody.create(null, new byte[0]);
        Request.Builder request = new Request.Builder().url(origin).method(method, payload);
        for (Map.Entry<String,String> entry : headers.entrySet()) request.header(entry.getKey(), entry.getValue());
        Call call = requestClient.newCall(request.build()); Runnable cancel = call::cancel;
        RequestScope.onCancel(cancel);
        try {
            Response response = call.execute();
            try {
                RequestScope.checkCurrent();
                if (!current.allowed()) throw new InterruptedIOException("账号上下文已变化，请重新打开片源");
                return new Reply(response, cancel);
            }
            catch (IOException failure) { response.close(); throw failure; }
        } catch (IOException | RuntimeException | Error failure) {
            RequestScope.offCancel(cancel); call.cancel(); throw failure;
        }
    }
    static final class Reply implements AutoCloseable {
        private final Response response; private final Runnable cancel;
        private final RequestScope scope;
        private final Object ownership = new Object(), reads = new Object();
        private final InputStream stream;
        private boolean closeRequested, readActive, cancelPending, closeClaimed;
        Reply(Response response, Runnable cancel) {
            this.response = response; this.cancel = cancel; this.scope = RequestScope.current();
            final InputStream raw = response.body() == null ? null : response.body().byteStream();
            stream = raw == null ? null : new InputStream() {
                @Override public int read() throws IOException {
                    synchronized (reads) { beginRead(); try { return raw.read(); } finally { endRead(); } }
                }
                @Override public int read(byte[] value, int offset, int length) throws IOException {
                    synchronized (reads) { beginRead(); try { return raw.read(value, offset, length); } finally { endRead(); } }
                }
                @Override public long skip(long count) throws IOException {
                    synchronized (reads) { beginRead(); try { return raw.skip(count); } finally { endRead(); } }
                }
                @Override public int available() throws IOException {
                    synchronized (reads) { beginRead(); try { return raw.available(); } finally { endRead(); } }
                }
                @Override public void close() { Reply.this.close(); }
            };
        }
        private void beginRead() throws InterruptedIOException {
            synchronized (ownership) {
                if (closeRequested) throw new InterruptedIOException("Response already closed");
                readActive = true;
            }
        }
        private boolean claimClose() {
            if (!closeRequested || readActive || cancelPending || closeClaimed) return false;
            closeClaimed = true; return true;
        }
        private void endRead() {
            boolean finish;
            synchronized (ownership) { readActive = false; finish = claimClose(); }
            if (finish) response.close();
        }
        int code() { return response.code(); }
        String encoding() { return response.header("Content-Encoding", ""); }
        String url() { return response.request().url().toString(); }
        String header(String name) { return response.header(name); }
        Map<String,List<String>> headers() { return response.headers().toMultimap(); }
        void readTimeout(int milliseconds) {
            if (response.body() == null) return;
            if (milliseconds == 0) response.body().source().timeout().clearTimeout();
            else response.body().source().timeout().timeout(milliseconds, TimeUnit.MILLISECONDS);
        }
        InputStream body() throws IOException {
            if (stream == null) throw new IOException("站点未返回响应正文");
            return stream;
        }
        @Override public void close() {
            boolean abort, finish;
            synchronized (ownership) {
                if (closeRequested) return;
                closeRequested = true; abort = readActive; cancelPending = abort;
                finish = claimClose();
            }
            if (scope != null) scope.cancelListeners.remove(cancel);
            if (!abort) { if (finish) response.close(); return; }
            // OkHttp close may drain unread bytes. Never do that concurrently with
            // an active Okio read: cancellation stops the socket, but its reader
            // still has to leave AsyncTimeout before the body can be closed.
            try { cancel.run(); }
            finally {
                synchronized (ownership) { cancelPending = false; finish = claimClose(); }
                if (finish) response.close();
            }
            // If a read is still unwinding, endRead owns the one physical close.
        }
    }

    static final class CookieStore {
        static final int MAX_COOKIES = 128, MAX_BYTES = 64 * 1024, MAX_COOKIE_BYTES = 8192;
        private final LinkedHashMap<String,Cookie> entries = new LinkedHashMap<>(16, .75f, true);
        private int bytes;
        private String key(Cookie c) { return c.name() + "\n" + c.domain() + "\n" + c.path(); }
        synchronized void save(List<Cookie> values) {
            prune();
            for (Cookie cookie : values) {
                String key = key(cookie); Cookie old = entries.remove(key); if (old != null) bytes -= size(old);
                int size = size(cookie);
                if (cookie.expiresAt() <= System.currentTimeMillis() || size > MAX_COOKIE_BYTES) continue;
                entries.put(key, cookie); bytes += size;
            }
            Iterator<Cookie> it = entries.values().iterator();
            while (entries.size() > MAX_COOKIES || bytes > MAX_BYTES) { bytes -= size(it.next()); it.remove(); }
        }
        synchronized List<Cookie> load(HttpUrl url) {
            prune(); List<Cookie> result = new ArrayList<>(); List<String> used = new ArrayList<>();
            for (Map.Entry<String,Cookie> entry : entries.entrySet())
                if (entry.getValue().matches(url)) { result.add(entry.getValue()); used.add(entry.getKey()); }
            for (String key : used) entries.get(key);
            return result;
        }
        private void prune() {
            long now = System.currentTimeMillis(); Iterator<Cookie> it = entries.values().iterator();
            while (it.hasNext()) { Cookie cookie = it.next(); if (cookie.expiresAt() <= now) { bytes -= size(cookie); it.remove(); } }
        }
        private int size(Cookie cookie) { return cookie.toString().length() * 2; }
        synchronized int count() { prune(); return entries.size(); }
        synchronized int bytes() { prune(); return bytes; }
    }
}
