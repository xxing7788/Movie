// Copyright (C) 2026 Movie maintainers
// SPDX-License-Identifier: GPL-3.0-only
package com.pilipala.marcomovie;

import java.io.*;
import java.net.*;
import javax.net.ssl.SSLException;
import org.json.*;

/** Direct first, same-repository public API fallback. Never supplies authentication. */
final class GithubUpdateTransport {
    static final int MAX_FEED = 32768, MAX_API = 131072;

    interface Opener {
        HttpURLConnection open(String address) throws Exception;
    }

    interface Decoder {
        byte[] decode(String encoded) throws Exception;
    }

    interface Control {
        boolean cancelled();
        void opened(HttpURLConnection connection);
        void closed(HttpURLConnection connection);
    }

    private final Opener opener;
    private final Decoder decoder;
    private final Control control;

    GithubUpdateTransport(Opener opener, Decoder decoder, Control control) {
        this.opener = opener;
        this.decoder = decoder;
        this.control = control;
    }

    private void check() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || (control != null && control.cancelled()))
            throw new InterruptedIOException("update cancelled");
    }

    private void close(HttpURLConnection connection) {
        try {
            connection.disconnect();
        } finally {
            if (control != null) control.closed(connection);
        }
    }

    static final class HttpFailure extends IOException {
        final int status;

        HttpFailure(int status) {
            super("HTTP " + status);
            this.status = status;
        }
    }

    private static boolean networkFailure(Exception error) {
        return error instanceof SocketTimeoutException
                || error instanceof UnknownHostException
                || error instanceof ConnectException
                || error instanceof NoRouteToHostException
                || error instanceof SocketException
                || error instanceof EOFException
                || error instanceof SSLException
                || (error instanceof HttpFailure
                        && ((HttpFailure) error).status >= 500
                        && ((HttpFailure) error).status <= 504);
    }

    /** Only small feeds are eagerly read, so body timeouts can also use the API. */
    HttpURLConnection open(String address, long offset) throws Exception {
        check();
        if (!UpdatePolicy.feedUrl(address)) return direct(address, offset);
        if (offset != 0) throw new IOException("feed offset");
        byte[] body;
        String source = "raw";
        try {
            body = small(address, MAX_FEED);
        } catch (Exception error) {
            check();
            if (!networkFailure(error)) throw error;
            body = decodeContent(
                    new JSONObject(new String(small(UpdatePolicy.contentApi(address), MAX_API), "UTF-8")),
                    address, decoder);
            source = "github-api";
        }
        check();
        return new FeedConnection(address, body, source);
    }

    /** A single alternate attempt for the same expected artifact, never another edition/tag. */
    HttpURLConnection openArtifactApi(String canonical, long offset, long size, String sha)
            throws Exception {
        check();
        if (offset < 0 || offset >= size || size > UpdatePolicy.MAX_APK
                || sha == null || !sha.matches("[a-f0-9]{64}"))
            throw new IOException("artifact bounds");
        JSONObject release = new JSONObject(new String(small(UpdatePolicy.releaseApi(canonical), MAX_API), "UTF-8"));
        String address = assetUrl(release, canonical, size, sha);
        check();
        return direct(address, offset);
    }

    private HttpURLConnection direct(String address, long offset) throws Exception {
        if (offset < 0) throw new IOException("negative offset");
        for (int hops = 0; hops < 6; hops++) {
            check();
            if (!UpdatePolicy.transferUrl(address)) throw new SecurityException("untrusted update route");
            HttpURLConnection connection = opener.open(address);
            boolean returned = false;
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(12000);
                connection.setReadTimeout(45000);
                connection.setUseCaches(false);
                connection.setRequestProperty("User-Agent", "Movie-Updater");
                connection.setRequestProperty("Accept-Encoding", "identity");
                if (offset > 0) connection.setRequestProperty("Range", "bytes=" + offset + "-");
                if (UpdatePolicy.apiUrl(address)) {
                    String accept = UpdatePolicy.contentApiUrl(address)
                            ? "application/vnd.github.object+json"
                            : address.startsWith(UpdatePolicy.API + "releases/assets/")
                                    ? "application/octet-stream" : "application/vnd.github+json";
                    connection.setRequestProperty("Accept", accept);
                    connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
                }
                // Register before connect/response headers, not just before reading a body.
                if (control != null) control.opened(connection);
                check();
                int status = connection.getResponseCode();
                check();
                if (status == 200 || (offset > 0 && status == 206)) {
                    returned = true;
                    return connection;
                }
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String next = connection.getHeaderField("Location");
                    if (next == null) throw new IOException("redirect missing");
                    String resolved = new URI(address).resolve(next).toString();
                    // Do not allow metadata requests to become arbitrary downloads, or
                    // an APK redirect to turn into a feed/API metadata response.
                    boolean binary = UpdatePolicy.apkUrl(address)
                            || address.startsWith(UpdatePolicy.API + "releases/assets/")
                            || "release-assets.githubusercontent.com".equals(new URI(address).getHost())
                            || "objects.githubusercontent.com".equals(new URI(address).getHost());
                    String host = new URI(resolved).getHost();
                    if (!binary || !("release-assets.githubusercontent.com".equals(host)
                            || "objects.githubusercontent.com".equals(host))
                            || !UpdatePolicy.transferUrl(resolved))
                        throw new SecurityException("untrusted update redirect");
                    address = resolved;
                } else {
                    throw new HttpFailure(status);
                }
            } finally {
                if (!returned) close(connection);
            }
        }
        throw new IOException("redirect limit");
    }

    private byte[] small(String address, int limit) throws Exception {
        HttpURLConnection connection = direct(address, 0);
        try {
            int declared = connection.getContentLength();
            if (declared > limit) throw new IOException("response limit");
            try (InputStream in = connection.getInputStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] bytes = new byte[4096];
                int count;
                while ((count = in.read(bytes)) != -1) {
                    check();
                    if (out.size() + count > limit) throw new IOException("response limit");
                    out.write(bytes, 0, count);
                }
                check();
                if (declared >= 0 && out.size() != declared) throw new EOFException("response truncated");
                return out.toByteArray();
            }
        } finally {
            close(connection);
        }
    }

    static byte[] decodeContent(JSONObject file, String rawFeed, Decoder decoder) throws Exception {
        if (!UpdatePolicy.feedUrl(rawFeed)) throw new IOException("feed route");
        String name = rawFeed.substring(UpdatePolicy.FEED.length());
        long size = file.getLong("size");
        if (!"file".equals(file.getString("type"))
                || !name.equals(file.getString("name"))
                || !("updates/" + name).equals(file.getString("path"))
                || !"base64".equals(file.getString("encoding"))
                || size <= 0 || size > MAX_FEED) throw new IOException("contents identity");
        String encoded = file.getString("content");
        if (encoded.length() > 65536) throw new IOException("encoded contents limit");
        String compact = encoded.replaceAll("[\\r\\n\\t ]", "");
        if (compact.length() % 4 != 0 || !compact.matches("[A-Za-z0-9+/]*={0,2}"))
            throw new IOException("contents encoding");
        byte[] decoded = decoder.decode(compact);
        if (decoded == null || decoded.length != size) throw new IOException("contents size");
        return decoded;
    }

    static String assetUrl(JSONObject release, String canonical, long size, String sha)
            throws Exception {
        UpdatePolicy.ArtifactRoute route = UpdatePolicy.artifactRoute(canonical);
        if (size <= 0 || size > UpdatePolicy.MAX_APK || sha == null || !sha.matches("[a-f0-9]{64}"))
            throw new IOException("artifact bounds");
        if (!route.tag.equals(release.getString("tag_name")) || release.getBoolean("draft")
                || release.getBoolean("prerelease") != route.preview)
            throw new IOException("release identity");
        JSONArray assets = release.getJSONArray("assets");
        if (assets.length() > 100) throw new IOException("assets limit");
        String found = null;
        for (int index = 0; index < assets.length(); index++) {
            JSONObject asset = assets.getJSONObject(index);
            if (!route.file.equals(asset.optString("name"))) continue;
            if (found != null || !"uploaded".equals(asset.getString("state"))
                    || !canonical.equals(asset.getString("browser_download_url"))
                    || asset.getLong("size") != size) throw new IOException("asset identity");
            if (asset.has("digest") && !asset.isNull("digest")
                    && !("sha256:" + sha).equals(asset.getString("digest")))
                throw new IOException("asset digest");
            found = UpdatePolicy.assetApi(asset.getLong("id"));
        }
        if (found == null) throw new IOException("asset missing");
        return found;
    }

    private static final class FeedConnection extends HttpURLConnection {
        private final byte[] body;
        private final String source;
        private boolean closed;

        FeedConnection(String address, byte[] body, String source) throws Exception {
            super(new URL(address));
            this.body = body;
            this.source = source;
        }

        public void connect() { connected = true; }
        public void disconnect() { closed = true; }
        public boolean usingProxy() { return false; }
        public int getResponseCode() { return 200; }
        public int getContentLength() { return body.length; }
        public String getHeaderField(String name) {
            if ("X-Movie-Update-Source".equalsIgnoreCase(name)) return source;
            if ("Content-Length".equalsIgnoreCase(name)) return String.valueOf(body.length);
            if ("Content-Type".equalsIgnoreCase(name)) return "application/json";
            return null;
        }
        public InputStream getInputStream() throws IOException {
            if (closed) throw new IOException("feed closed");
            return new ByteArrayInputStream(body);
        }
    }
}
