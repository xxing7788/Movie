package com.pilipala.marcomovie;

import java.util.Map;

/** Keep application proxy authority separate from the source's upstream HTTP metadata. */
final class PlaybackRequestHeaders {
    private PlaybackRequestHeaders() {}
    static Map<String, String> forAddress(String address, Map<String, String> headers) {
        return ProxyAddress.requestHeaders(address,
                com.pilipala.catpaw.CatPawHost.playbackHeaders(address, headers));
    }
}
