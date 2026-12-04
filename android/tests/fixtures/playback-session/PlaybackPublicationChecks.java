package com.pilipala.marcomovie;

public final class PlaybackPublicationChecks {
    static int checks;
    static void check(boolean value, String label) { if (!value) throw new AssertionError(label); checks++; }
    static PlaybackSession<MoviePlayer> owner() { return new PlaybackSession<>(MoviePlayer::release, null); }
    static void publish(MainActivity a, PlaybackSession<MoviePlayer>.Token token, MoviePlayer ready,
            boolean system, Surface surface, boolean[] dispatched) {
        PlaybackController.publish(a, token, ready, system, new Surface[] {surface}, dispatched,
                new VideoOutput(), a.generation, a.playbackSession);
    }
    static void dropped() {
        MainActivity a = new MainActivity(); PlaybackSession<MoviePlayer> owner = a.playbackLifecycle;
        MoviePlayer ready = new MoviePlayer(); publish(a, owner.begin(), ready, false, new Surface(), new boolean[] {true});
        PlaybackController.releasePlayer(a); a.ui.jobs.clear();
        check(ready.released == 1, "discarded publication callback must not leak the initialized player");
        check(a.player == null && owner.ownedCount() == 0, "dropped publication never adopts into old Activity");
    }
    static void rejected() {
        MainActivity a = new MainActivity(); a.ui.reject = true;
        PlaybackSession<MoviePlayer> owner = owner(); MoviePlayer ready = new MoviePlayer();
        publish(a, owner.begin(), ready, false, new Surface(), new boolean[] {true});
        check(ready.released == 1, "rejected UI publication must release initialized player");
    }
    public static void main(String[] args) {
        if (args.length > 0) { if (args[0].equals("dropped")) dropped(); else rejected(); return; }
        dropped(); rejected();
        MainActivity a = new MainActivity(); PlaybackSession<MoviePlayer> owner = owner();
        PlaybackSession<MoviePlayer>.Token token = owner.begin(); MoviePlayer ready = new MoviePlayer();
        publish(a, token, ready, false, new Surface(), new boolean[] {true}); a.ui.drain();
        check(a.player == ready && ready.surfaces == 1 && ready.sizes == 1, "actual publication binds ready player and current surface size");
        owner.invalidate(); check(ready.released == 0, "actual publication keeps player alive for history before release");
        check(owner.releaseOwned(a.player) && ready.released == 1, "published player's release is owned exactly once");

        a = new MainActivity(); owner = owner(); token = owner.begin(); ready = new MoviePlayer();
        publish(a, token, ready, false, new Surface(), new boolean[] {true}); a.generation++; a.ui.drain();
        check(a.player == null && ready.released == 1 && owner.ownedCount() == 0, "generation gate releases stale initialized player");
        token = owner.begin(); ready = new MoviePlayer(); boolean[] dispatched = {true};
        publish(a, token, ready, true, null, dispatched); a.ui.drain();
        check(a.player == null && ready.released == 1 && !dispatched[0], "missing system surface permits a clean initialization retry");
        MoviePlayer retry = new MoviePlayer(); publish(a, token, retry, true, new Surface(), dispatched); a.ui.drain();
        check(a.player == retry && retry.released == 0, "same session can adopt retry after missing system surface");
        owner.invalidate(); owner.releaseActive();
        a = new MainActivity(); owner = a.playbackLifecycle; token = owner.begin(); a.expectedToken = token;
        ready = new MoviePlayer(); publish(a, token, ready, false, new Surface(), new boolean[] {true}); a.ui.drain();
        Controls controls = a.playbackControls;
        PlaybackController.releasePlayer(a);
        check(a.revokedBeforeHistory && a.savedPosition == 12345, "actual release revokes callbacks before history without releasing active decoder early");
        check(ready.released == 1 && a.player == null && controls.closed && a.playbackControls == null,
                "actual release clears owned decoder and controls exactly once");
        check(a.hdrOff && a.window.cleared && owner.ownedCount() == 0, "actual release clears HDR/window and session ownership");
        PlaybackController.releasePlayer(a); check(ready.released == 1, "repeated actual release cannot release previous decoder twice");

        a = new MainActivity(); owner = a.playbackLifecycle; token = owner.begin(); a.expectedToken = token;
        ready = new MoviePlayer(); publish(a, token, ready, false, new Surface(), new boolean[] {true}); a.ui.drain();
        controls = a.playbackControls;
        PlaybackController.prepareInPlaceSwitch(a, new Cms.Line(), new Cms.Episode());
        check(a.revokedBeforeHistory && a.savedPosition == 12345 && ready.released == 1 && a.player == null,
                "actual in-place switch saves old position then releases owned decoder");
        check(a.playerChrome.switches == 1 && a.playbackControls == controls && !controls.closed,
                "in-place switch preserves overlay and switches episode instead of full-page teardown");

        a = new MainActivity(); owner = owner(); token = owner.begin(); ready = new MoviePlayer();
        publish(a, token, ready, false, new Surface(), new boolean[] {true});
        owner.invalidate(); a.playbackSession++; PlaybackSession<MoviePlayer>.Token replacement = owner.begin();
        MoviePlayer latest = new MoviePlayer(); publish(a, replacement, latest, false, new Surface(), new boolean[] {true}); a.ui.drain();
        check(ready.released == 1 && a.player == latest && latest.released == 0, "old UI callback cannot double-release or overwrite newest initialized player");
        owner.invalidate(); owner.releaseActive();
        System.out.println("ALL PASS PlaybackPublicationChecks: " + checks + "; actual production publication prefix with UI/player doubles");
    }
}
