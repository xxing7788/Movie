package com.pilipala.marcomovie;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.net.HttpURLConnection;
import java.io.InterruptedIOException;
import java.util.*;
import java.util.concurrent.*;

/** Two speculative full segments, never whole movies. Session-local and not persisted. */
final class HlsVodPrefetch implements AutoCloseable {
    static final int MAX_SEGMENT_BYTES = 2 * 1024 * 1024;
    static final int LOOK_AHEAD = 2;
    static final class Response {
        final int code;
        final String mime;
        final byte[] bytes;
        final long length;
        final String contentRange;
        final HttpURLConnection upstream;
        volatile RequestScope owner;
        Response(int code, String mime, byte[] bytes) {
            this.code = code; this.mime = mime; this.bytes = bytes;
            this.length = bytes.length; contentRange = null; upstream = null; owner = null;
        }
        Response(int code, String mime, long length, String contentRange, HttpURLConnection upstream) {
            this.code = code; this.mime = mime; this.bytes = null;
            this.length = length; this.contentRange = contentRange; this.upstream = upstream;
            owner = RequestScope.current();
        }
        InputStream open() throws IOException {
            if (bytes != null) return new ByteArrayInputStream(bytes);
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
            if (upstream != null) {
                if (owner != null) owner.connections.remove(upstream);
                upstream.disconnect();
            }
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
    private boolean closed, suspended;
    volatile int started, hits, misses, streamedHandoffs;
    private final class Job {
        final RequestScope scope = new RequestScope();
        volatile boolean begun;
        final FutureTask<Response> task;
        Job(String address) {
            task = new FutureTask<>(() -> scope.call(() -> {
                begun = true;
                Response result = fetcher.fetch(address);
                if (result != null && (result.code == 401 || result.code == 403 || result.code == 429))
                    suspend(address);
                return result;
            }));
        }
        void cancel() { scope.cancel(); task.cancel(true); }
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

    private synchronized void suspend(String deniedAddress) {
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
        synchronized (this) {
            if (closed) return null;
            Plan plan = null; int index = -1;
            for (Plan candidate : playlists.values()) {
                int found = candidate.addresses.indexOf(address);
                if (found >= 0) { plan = candidate; index = found; break; }
            }
            if (plan == null) return null;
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
            current = jobs.get(address);
            for (String next : wanted) {
                if (suspended || next.equals(address) || jobs.containsKey(next)) continue;
                Job job = new Job(next);
                try { workers.execute(job.task); jobs.put(next, job); started++; }
                catch (RejectedExecutionException full) { job.cancel(); }
            }
        }
        if (current == null) { misses++; return null; }
        try {
            // Speculative work still queued behind another session must not delay the actual
            // player. Removing it before execution guarantees the foreground is the only GET.
            if (!current.begun && workers.remove(current.task)) {
                current.cancel(); misses++; return null;
            }
            Response result = current.task.get(30, TimeUnit.SECONDS);
            if (result != null && result.code == 200) {
                if (result.bytes != null) hits++; else streamedHandoffs++;
            }
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("HLS prefetch interrupted");
        } catch (CancellationException canceled) {
            throw new InterruptedIOException("HLS prefetch canceled");
        } catch (ExecutionException | TimeoutException failed) {
            // Speculation has no retry loop. A normal foreground read may try once instead.
            current.cancel(); return null;
        } finally {
            synchronized (this) { if (jobs.get(address) == current) jobs.remove(address); }
        }
    }
    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        for (Job job : jobs.values()) job.cancel();
        jobs.clear(); playlists.clear(); workers.purge();
    }
}
