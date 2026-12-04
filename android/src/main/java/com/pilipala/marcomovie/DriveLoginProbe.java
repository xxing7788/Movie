package com.pilipala.marcomovie;

import java.util.*;

/** A successful empty reply means signed out; a failed reply means unknown, never signed out. */
final class DriveLoginProbe {
    private final Set<String> found = new LinkedHashSet<>();
    private int responses;
    private boolean complete = true;
    void add(Set<String> response) {
        responses++;
        if (response == null) complete = false;
        else found.addAll(response);
    }
    boolean complete() { return responses > 0 && complete; }
    Boolean loggedIn(String key) {
        if (found.contains(key)) return Boolean.TRUE;
        return complete() ? Boolean.FALSE : null;
    }
    int confirmedCount() { return found.size(); }
}
