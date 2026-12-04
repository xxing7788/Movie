package com.pilipala.marcomovie;

import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.CookiePolicy;

/** Preserve legacy HTTP source cookie handling without making Gold reset process-wide state. */
final class ApplicationHttpCookies {
    private ApplicationHttpCookies() { }
    static synchronized void initialize() {
        try {
            if (CookieHandler.getDefault() == null)
                CookieHandler.setDefault(new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER));
        } catch (SecurityException restricted) { /* Respect the environment's existing policy. */ }
    }
}
