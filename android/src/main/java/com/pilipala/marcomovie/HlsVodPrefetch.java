package com.pilipala.marcomovie;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Two speculative full segments, never whole movies. Session-local and not persisted. */
final class HlsVodPrefetch implements AutoCloseable {
    static final int MAX_SEGMENT_BYTES = 2 * 1024 * 1024;
    static final int LOOK_AHEAD = 2;
    private static final int WAIT_SECONDS = 30;
    static final class Response {
        final int code;
        final String mime;
        final byte[] bytes;
        final long length;
        final String contentRange;
        final HttpURLConnection upstream;
        final BufferedBody buffered;
        volatile RequestScope owner;
        Runnable onClose;
        Response(int code, String mime, byte[] bytes) {
            this.code = code; this.mime = mime; this.bytes = bytes;
            this.length = bytes.length; contentRange = null; upstream = null; owner = null; buffered = null;
        }
        Response(int code, String mime, long length, String contentRange, HttpURLConnection upstream) {
            this.code = code; this.mime = mime; this.bytes = null;
            this.length = length; this.contentRange = contentRange; this.upstream = upstream;
            owner = RequestScope.current(); buffered = null;
        }
        private Response(Response source, BufferedBody buffered) {
            code = source.code; mime = source.mime; length = source.length; contentRange = source.contentRange;
            bytes = null; upstream = null; owner = null; this.buffered = buffered;
        }
        InputStream open() throws IOException {
            if (bytes != null) return new ByteArrayInputStream(bytes);
            if (buffered != null) return buffered.open();
            RequestScope foreground = RequestScope.current();
            if (foreground != null && foreground != owner) {
                // Once claimed, LocalProxy's foreground cancellation must reach this socket.
                RequestScope.attach(upstream);
                RequestScope previous = owner;
                owner = foreground;
                if (previous != null) previous.connections.remove(upstream);
            }
            return upstream.getInputStream();
        }
        void close() {
            try {
                if (buffered != null) buffered.close();
                if (upstream != null) {
                    if (owner != null) owner.connections.remove(upstream);
                    upstream.disconnect();
                }
            } finally { if (onClose != null) onClose.run(); }
        }
    }

    /** A single upstream reader publishes successive portions of one bounded segment. */
    private static final class BufferedBody {
        final byte[] data;
        final Runnable abort;
        int available;
        boolean opened, closed;
        IOException failure;

        BufferedBody(int length, Runnable abort) {
            data = new byte[length];
            this.abort = abort;
        }

        void fill(InputStream in) throws IOException {
            int position = 0;
            while (position < data.length) {
                RequestScope.checkCurrent();
                int n = in.read(data, position, Math.min(64 * 1024, data.length - position));
                if (n < 0) throw new EOFException("Short HLS speculative segment");
                if (n == 0) {
                    int one = in.read();
                    if (one < 0) throw new EOFException("Short HLS speculative segment");
                    data[position] = (byte) one;
                    n = 1;
                }
                position += n;
                synchronized (this) {
                    available = position;
                    notifyAll();
                }
            }
        }

        synchronized void fail(IOException error) {
            failure = error;
            notifyAll();
        }

        synchronized boolean complete() { return available == data.length && failure == null && !closed; }

        synchronized InputStream open() throws IOException {
            if (opened || closed) throw new InterruptedIOException("HLS segment already consumed or cancelled");
            opened = true;
            return new InputStream() {
                private int position;
                @Override public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }
                @Override public int read(byte[] dest, int offset, int length) throws IOException {
                    if (length == 0) return 0;
                    synchronized (BufferedBody.this) {
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
                        while (!closed && failure == null && position == available && position < data.length) {
                            long remaining = deadline - System.nanoTime();
                            if (remaining <= 0) throw new SocketTimeoutException("HLS segment bytes timed out");
                            try { TimeUnit.NANOSECONDS.timedWait(BufferedBody.this, remaining); }
                            catch (InterruptedException stop) {
                                Thread.currentThread().interrupt();
                                throw new InterruptedIOException("HLS segment read interrupted");
                            }
                        }
                        if (closed) throw new InterruptedIOException("HLS segment cancelled");
                        int n = Math.min(length, available - position);
                        if (n > 0) {
                            System.arraycopy(data, position, dest, offset, n);
                            position += n;
                            return n;
                        }
                        if (failure != null) throw failure;
                        return -1;
                    }
                }
                @Override public void close() { BufferedBody.this.close(); }
            };
        }

        synchronized void stop() { closed = true; notifyAll(); }

        void close() {
            boolean unfinished;
            synchronized (this) {
                if (closed) return;
                unfinished = available < data.length && failure == null;
                closed = true;
                notifyAll();
            }
            if (unfinished) abort.run();
        }
    }
    interface Fetcher { Response fetch(String address) throws IOException; }
    private final Fetcher fetcher;
    private static final ThreadPoolExecutor workers = createWorkers();
    private static ThreadPoolExecutor createWorkers() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(LOOK_AHEAD, LOOK_AHEAD, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(LOOK_AHEAD), r -> {
                    Thread t = new Thread(r, "hls-vod-prefetch"); t.setDaemon(true); return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private static final class Plan {
        final List<String> addresses;
        final Set<String> barriers;
        Plan(List<String> addresses, Set<String> barriers) {
            this.addresses = new ArrayList<>(addresses); this.barriers = new HashSet<>(barriers);
        }
    }
    private final Map<String, Plan> playlists = new LinkedHashMap<>();
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    // Once claimed, another speculative failure, rendition, or seek cannot discard the response.
    private final Map<String, Job> claims = new HashMap<>();
    private boolean closed, suspended;
    volatile int started, hits, misses, streamedHandoffs;
    private final class Job {
        final RequestScope scope = new RequestScope();
        volatile boolean begun;
        final AtomicBoolean cancelled = new AtomicBoolean();
        volatile Response response;
        final CountDownLatch headers = new CountDownLatch(1);
        final FutureTask<Void> task;
        Job(String address) {
            task = new FutureTask<>(() -> {
                try {
                    scope.call(() -> {
                        begun = true;
                        Response source = fetcher.fetch(address);
                        if (cancelled.get()) {
                            if (source != null) source.close();
                            return null;
                        }
                        if (source != null && (source.code == 401 || source.code == 403 || source.code == 429))
                            suspend(address, this);
                        if (source == null || source.upstream == null || source.code != 200
                                || source.length <= 0 || source.length > MAX_SEGMENT_BYTES) {
                            // Unknown and large responses retain the unbuffered socket handoff.
                            response = source;
                            return null;
                        }
                        try {
                            BufferedBody body = new BufferedBody((int) source.length, this::cancel);
                            response = new Response(source, body);
                            headers.countDown();
                            try (InputStream in = source.open()) { body.fill(in); }
                            catch (IOException error) { body.fail(error); }
                            catch (RuntimeException error) {
                                body.fail(new IOException("HLS speculative body read failed", error));
                            } catch (Error error) {
                                body.fail(new IOException("HLS speculative body read failed", error));
                                throw error;
                            }
                        } finally {
                            source.close();
                        }
                        return null;
                    });
                } finally { headers.countDown(); }
                return null;
            });
        }
        void cancel() {
            if (!cancelled.compareAndSet(false, true)) return;
            Response published = response;
            if (published != null && published.buffered != null) published.buffered.stop();
            task.cancel(true);
            headers.countDown();
            scope.cancel();
        }
    }
    HlsVodPrefetch(Fetcher fetcher) { this.fetcher = fetcher; }

    synchronized void playlist(String identity, List<String> addresses) {
        playlist(identity, addresses, Collections.emptySet());
    }
    synchronized void playlist(String identity, List<String> addresses, Set<String> barriers) {
        if (closed || suspended || addresses.isEmpty()) return;
        playlists.put(identity, new Plan(addresses, barriers));
        while (playlists.size() > 4) playlists.remove(playlists.keySet().iterator().next());
    }

    private synchronized void suspend(String deniedAddress, Job denied) {
        if (closed || (jobs.get(deniedAddress) != denied && claims.get(deniedAddress) != denied)) return;
        suspended = true;
        Iterator<Map.Entry<String, Job>> iterator = jobs.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Job> entry = iterator.next();
            if (!entry.getKey().equals(deniedAddress)) { entry.getValue().cancel(); iterator.remove(); }
        }
        workers.purge();
    }

    synchronized void disable() {
        suspended = true;
        for (Job job : jobs.values()) job.cancel();
        jobs.clear(); playlists.clear(); workers.purge();
    }

    /** Called only for ordinary full GETs, not ranges/keys/init/live. */
    Response take(String address) throws IOException {
        Job current;
        boolean alreadyFailed;
        synchronized (this) {
            if (closed) return null;
            Plan plan = null; int index = -1;
            for (Plan candidate : playlists.values()) {
                int found = candidate.addresses.indexOf(address);
                if (found >= 0) { plan = candidate; index = found; break; }
            }
            if (plan == null || claims.containsKey(address)) return null;
            List<String> sequence = plan.addresses;
            Set<String> wanted = new LinkedHashSet<>();
            for (int i = index; i < Math.min(sequence.size(), index + LOOK_AHEAD + 1); i++) {
                if (plan.barriers.contains(sequence.get(i))) break;
                wanted.add(sequence.get(i));
            }
            Iterator<Map.Entry<String, Job>> iterator = jobs.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, Job> entry = iterator.next();
                if (!wanted.contains(entry.getKey())) { entry.getValue().cancel(); iterator.remove(); }
            }
            workers.purge();
            current = jobs.remove(address);
            // A speculative gateway failure can be seconds old by the time the player
            // needs this segment. Never replay it as the result of the foreground GET.
            // Keep in-flight claims and all permission/rate-limit replies single-shot.
            Response prior = current == null ? null : current.response;
            alreadyFailed = prior != null && (prior.code == 502 || prior.code == 504
                    || prior.code == 408);
            if (current != null) claims.put(address, current);
            for (String next : wanted) {
                if (suspended || next.equals(address) || jobs.containsKey(next) || claims.containsKey(next)) continue;
                Job job = new Job(next);
                try { workers.execute(job.task); jobs.put(next, job); started++; }
                catch (RejectedExecutionException full) { job.cancel(); }
            }
        }
        if (current == null) { misses++; return null; }
        RequestScope foreground = RequestScope.current();
        Runnable cancel = current::cancel;
        boolean handedOff = false;
        try {
            // Speculative work still queued behind another session must not delay the actual
            // player. Removing it before execution guarantees the foreground is the only GET.
            if (!current.begun && workers.remove(current.task)) {
                current.cancel(); misses++; return null;
            }
            RequestScope.onCancel(cancel);
            if (!current.headers.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new SocketTimeoutException("HLS segment headers timed out");
            }
            if (current.cancelled.get()) throw new InterruptedIOException("HLS prefetch canceled");
            RequestScope.checkCurrent();
            Response result = current.response;
            if (result == null) { misses++; return null; }
            if (alreadyFailed) {
                result.close();
                misses++;
                return null;
            }
            if (result.upstream != null || result.buffered != null) {
                result.onClose = () -> finishClaim(address, current, foreground, cancel);
                handedOff = true;
            }
            if (result.code == 200) {
                if (result.bytes != null || (result.buffered != null && result.buffered.complete())) hits++;
                else streamedHandoffs++;
            }
            return result;
        } catch (InterruptedException interrupted) {
            current.cancel();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("HLS prefetch interrupted");
        } catch (InterruptedIOException interrupted) {
            current.cancel();
            throw interrupted;
        } finally {
            if (!handedOff) finishClaim(address, current, foreground, cancel);
        }
    }
    private void finishClaim(String address, Job job, RequestScope foreground, Runnable cancel) {
        if (foreground != null) foreground.cancelListeners.remove(cancel);
        synchronized (this) { if (claims.get(address) == job) claims.remove(address); }
    }
    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        for (Job job : jobs.values()) job.cancel();
        for (Job job : claims.values()) job.cancel();
        jobs.clear(); claims.clear(); playlists.clear(); workers.purge();
    }
}
