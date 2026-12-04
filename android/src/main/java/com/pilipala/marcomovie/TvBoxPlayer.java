package com.pilipala.marcomovie;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import tv.danmaku.ijk.media.player.IjkMediaPlayer;

/**
 * TVBox 播放内核适配器。
 *
 * <p>底层是 TVBox 自带的真实 ijkplayer（libijkffmpeg / libijksdl / libplayer），上层完全沿用
 * MarcoMovie 的 {@link MoviePlayer} 契约，因此 PlayerChrome / PlaybackControls 的菜单样式不变。
 */
public final class TvBoxPlayer extends MoviePlayer {
    private final IjkMediaPlayer ijk;
    private final Handler main = new Handler(Looper.getMainLooper());
    private OnPreparedListener preparedListener;
    private OnCompletionListener completionListener;
    private OnVideoSizeChangedListener sizeListener;
    private OnErrorListener errorListener;
    private String lastError = "";
    private boolean released;
    private boolean failed;
    private int lastWhat, lastExtra;
    private boolean seeking;
    private int queuedSeek = -1;
    private long prepareStarted, firstFrameMs = -1;
    private int lastKnownPosition, lastKnownDuration;

    public TvBoxPlayer(Context context) {
        super(context, false);
        ijk = onPlayerMain(IjkMediaPlayer::new);
        try {
            onPlayerMain(() -> {
                ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", 1);
                ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "opensles", 0);
                // The controller applies resume/foreground policy; native must not race it.
                ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0);
                ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 1);
                ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "sync-av-start", 1);
                ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "enable-accurate-seek", 1);
                ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "accurate-seek-timeout", 1000);
                ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "dns_cache_clear", 1);
                ijk.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "rw_timeout", 30000000L);
                ijk.setOnPreparedListener(mp -> dispatch(() -> {
                    if (!failed && preparedListener != null) preparedListener.onPrepared(this);
                }));
                ijk.setOnCompletionListener(mp -> dispatch(() -> {
                    if (!failed && completionListener != null) completionListener.onCompletion(this);
                }));
                ijk.setOnVideoSizeChangedListener((mp, w, h, sar, dar) -> dispatch(() -> {
                    if (sizeListener != null) sizeListener.onVideoSizeChanged(this, w, h);
                }));
                ijk.setOnErrorListener((mp, what, extra) -> {
                    // Never wait on the main looper: IJK normally delivers this ON that looper.
                    dispatch(() -> reportError("TVBox IJK error " + what + "/" + extra,
                            normalizedError(what, extra), extra));
                    return true;
                });
                ijk.setOnSeekCompleteListener(mp -> dispatch(() -> {
                    seeking = false;
                    if (queuedSeek >= 0) {
                        int next = queuedSeek;
                        queuedSeek = -1;
                        seekTo(next);
                    } else {
                        observeSeekPosition(getCurrentPosition());
                    }
                }));
                ijk.setOnInfoListener((mp, what, extra) -> {
                    if (what == 3) dispatch(() -> {
                        if (firstFrameMs < 0)
                            firstFrameMs = android.os.SystemClock.elapsedRealtime() - prepareStarted;
                    });
                    return false;
                });
                return null;
            });
        } catch (RuntimeException | LinkageError failure) {
            // Constructor failure otherwise leaks an instance that PLAYER_INIT never receives.
            onPlayerMain(() -> { ijk.release(); return null; });
            throw failure;
        }
    }

    static int normalizedError(int what, int extra) {
        int code = extra != 0 ? extra : what;
        if (code == -1004) return 2001; // IMediaPlayer.MEDIA_ERROR_IO
        if (code == -110) return 2002;  // MEDIA_ERROR_TIMED_OUT
        if (code == -1007) return 3001; // MEDIA_ERROR_MALFORMED
        if (code == -1010) return 4005; // MEDIA_ERROR_UNSUPPORTED
        return 1000; // Unknown is not evidence of a decoder fault.
    }

    private void dispatch(Runnable work) {
        main.post(() -> { if (!released) work.run(); });
    }

    private void reportError(String message, int what, int extra) {
        if (released || failed) return;
        failed = true;
        seeking = false;
        queuedSeek = -1;
        lastError = message;
        lastWhat = what;
        lastExtra = extra;
        if (errorListener != null) errorListener.onError(this, what, extra);
    }

    private void command(String name, Runnable work) {
        onPlayerMain(() -> {
            if (released || failed) return null;
            try { work.run(); }
            catch (RuntimeException error) {
                reportError("TVBox IJK " + name + ": " + error.getClass().getSimpleName(), -10000, 0);
            }
            return null;
        });
    }

    @Override
    public void setOnPreparedListener(OnPreparedListener listener) {
        onPlayerMain(() -> { preparedListener = listener; return null; });
    }
    @Override
    public void setOnCompletionListener(OnCompletionListener listener) {
        onPlayerMain(() -> { completionListener = listener; return null; });
    }
    @Override
    public void setOnVideoSizeChangedListener(OnVideoSizeChangedListener listener) {
        onPlayerMain(() -> { sizeListener = listener; return null; });
    }
    @Override
    public void setOnErrorListener(OnErrorListener listener) {
        onPlayerMain(() -> {
            errorListener = listener;
            if (failed && listener != null)
                dispatch(() -> { if (errorListener == listener)
                    listener.onError(this, lastWhat, lastExtra); });
            return null;
        });
    }

    @Override
    public void setDataSource(Context unused, Uri uri, Map<String, String> headers) {
        // Setup errors must reach PLAYER_INIT's catch, not disappear into an endless spinner.
        onPlayerMain(() -> {
            if (released) throw new IllegalStateException("Player released");
            if (uri == null) throw new IllegalArgumentException("No media item");
            String url = uri.toString();
            if (url.startsWith("file://") && uri.getPath() != null) url = uri.getPath();
            ijk.setDataSource(url, PlaybackRequestHeaders.forAddress(url, headers));
            return null;
        });
    }
    @Override
    public void setSurface(Surface surface) {
        command("surface", () -> ijk.setSurface(surface));
    }
    @Override
    public void setSurfaceSize(int width, int height) {}
    @Override
    public void prepareAsync() {
        prepareStarted = android.os.SystemClock.elapsedRealtime();
        command("prepare", ijk::prepareAsync);
    }
    @Override
    public void start() { command("start", ijk::start); }
    @Override
    public void pause() { command("pause", ijk::pause); }
    public void stop() { command("stop", ijk::stop); }
    @Override
    public void seekTo(int ms) {
        command("seek", () -> {
            int target = Math.max(0, ms);
            if (seeking) { queuedSeek = target; return; }
            seeking = true;
            ijk.seekTo(target);
        });
    }
    @Override
    public boolean isPlaying() {
        return onPlayerMain(() -> !released && !failed && ijk.isPlaying());
    }
    private static int milliseconds(long value) {
        return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, value));
    }
    @Override
    public int getCurrentPosition() {
        return onPlayerMain(() -> {
            if (released) return 0;
            if (!failed) try { lastKnownPosition = milliseconds(ijk.getCurrentPosition()); }
            catch (IllegalStateException ignored) {}
            return lastKnownPosition;
        });
    }
    @Override
    public int getDuration() {
        return onPlayerMain(() -> {
            if (released) return 0;
            if (!failed) try { lastKnownDuration = milliseconds(ijk.getDuration()); }
            catch (IllegalStateException ignored) {}
            return lastKnownDuration;
        });
    }
    @Override
    public int getVideoWidth() {
        return onPlayerMain(() -> released ? 0 : ijk.getVideoWidth());
    }
    @Override
    public int getVideoHeight() {
        return onPlayerMain(() -> released ? 0 : ijk.getVideoHeight());
    }
    @Override
    public int getAudioSessionId() {
        return onPlayerMain(() -> released ? 0 : ijk.getAudioSessionId());
    }
    @Override
    public void setSpeed(float speed) { command("speed", () -> ijk.setSpeed(speed)); }
    @Override
    public float getSpeed() {
        return onPlayerMain(() -> released ? 1f : ijk.getSpeed(1f));
    }
    @Override
    public void setRepeatOne(boolean repeat) { command("repeat", () -> ijk.setLooping(repeat)); }
    @Override
    public void setOptions(JSONObject metadata) {}
    @Override
    public void configureDefaultAudio() {}
    @Override
    public void setAudioAttributes(android.media.AudioAttributes attributes) {}

    @Override
    public String playbackInfo() {
        return "TVBox IJK · " + videoResolution();
    }

    @Override
    public String videoResolution() {
        int w = getVideoWidth(), h = getVideoHeight();
        return w > 0 && h > 0 ? w + "x" + h : "";
    }

    @Override
    public List<String> mediaBadges() {
        List<String> badges = new ArrayList<>();
        int h = getVideoHeight();
        if (h >= 2160) badges.add("4K");
        else if (h >= 1080) badges.add("1080P");
        else if (h >= 720) badges.add("720P");
        badges.add("TVBox IJK");
        return badges;
    }

    @Override
    public boolean isHdrVideo() {
        return false;
    }

    @Override
    public boolean isUnsupportedDolbyVisionProfile5() {
        return false;
    }

    @Override
    public String activeVideoMimeType() {
        return "";
    }

    @Override
    public String getLastError() {
        return onPlayerMain(() -> lastError);
    }

    @Override
    public int softFallbackMode() {
        return 0;
    }

    @Override
    public String getFailureMessage(int code) {
        return "TVBox IJK 播放失败：" + lastError;
    }

    @Override
    public JSONObject decoderDiagnostics() {
        JSONObject out = new JSONObject();
        try {
            out.put("engine", "tvbox-ijk");
            out.put("resolution", videoResolution());
        } catch (Throwable ignored) {
        }
        return out;
    }

    @Override
    public long getFirstFrameMs() {
        return onPlayerMain(() -> firstFrameMs);
    }

    @Override
    public void setCuesListener(CueListener listener) {}

    @Override
    public void addExternalSubtitle(Uri subtitle, String name, String mime) {}

    @Override
    public void setSubtitleListener(SubtitleListener listener) {}

    @Override
    public void setOnTextTracksChangedListener(OnTextTracksChangedListener listener) {}

    @Override
    public void setOnAudioTracksChangedListener(OnAudioTracksChangedListener listener) {}

    @Override
    public void setOnHdrChangedListener(OnHdrChangedListener listener) {}

    @Override
    public List<String> trackLabels(int type) {
        return Collections.emptyList();
    }

    @Override
    public void selectTrack(int type, int index) {}

    @Override
    public void release() {
        onPlayerMain(() -> {
            if (released) return null;
            released = true;
            main.removeCallbacksAndMessages(null);
            seeking = false;
            queuedSeek = -1;
            setOnSeekPositionListener(null);
            preparedListener = null;
            completionListener = null;
            sizeListener = null;
            errorListener = null;
            ijk.setOnPreparedListener(null);
            ijk.setOnCompletionListener(null);
            ijk.setOnVideoSizeChangedListener(null);
            ijk.setOnErrorListener(null);
            ijk.setOnSeekCompleteListener(null);
            ijk.setOnInfoListener(null);
            ijk.release();
            return null;
        });
    }
}
