package com.pilipala.marcomovie;
public final class GoldUiGuardChecks {
    public static void main(String[] args) {
        int checks = 0;
        for (int state = 0; state < 5; state++) {
            MainActivity a = new MainActivity();
            if (state == 0) a.finishing = true;
            if (state == 1) a.destroyed = true;
            if (state == 2) a.switchingPrivacy = true;
            if (state == 3) a.foreground = false;
            GoldLoginServer.show(a);
            if (state < 4 && (a.opened != 0 || a.attached != 0)) throw new AssertionError("stale Gold UI must not reactivate account binding");
            if (state == 4 && (a.opened != 1 || a.attached != 1)) throw new AssertionError("foreground login remains available");
            checks++;
        }
        System.out.println("ALL PASS GoldUiGuardChecks: " + checks + "; actual show-entry prefix with UI doubles");
    }
}
