package android.net;
import java.net.URI;
public final class Uri {
    public static final Uri EMPTY = new Uri("");
    private final String raw;
    private final URI parsed;
    private Uri(String s) {
        this.raw = s == null ? "" : s;
        URI u = null;
        try { u = new URI(this.raw); } catch (Exception ignored) {}
        this.parsed = u;
    }
    public static Uri parse(String s) { return new Uri(s); }
    public String getScheme() { return parsed != null ? parsed.getScheme() : null; }
    public String getHost() { return parsed != null ? parsed.getHost() : null; }
    public int getPort() { return parsed != null ? parsed.getPort() : -1; }
    public String getPath() { return parsed != null ? parsed.getPath() : null; }
    public String getQuery() { return parsed != null ? parsed.getQuery() : null; }
    public String getLastPathSegment() {
        String p = getPath();
        if (p == null || p.isEmpty()) return null;
        int idx = p.lastIndexOf('/');
        return idx >= 0 ? p.substring(idx + 1) : p;
    }
    @Override public String toString() { return raw; }
    @Override public boolean equals(Object o) {
        return o instanceof Uri && raw.equals(((Uri) o).raw);
    }
    @Override public int hashCode() { return raw.hashCode(); }
}
