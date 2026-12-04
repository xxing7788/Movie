package com.pilipala.marcomovie;

import java.io.*;
import java.nio.file.Files;
import java.util.*;
import org.json.*;

/** Actual CMS parser, bundle merge and repository; only transport responses are synthetic. */
public final class CatSubscriptionRepositoryChecks {
    static int checks;
    static final String A = hash('a'), B = hash('b'), C = hash('c'), D = hash('d');
    static String hash(char value) { char[] text = new char[64]; Arrays.fill(text, value); return new String(text); }
    static void check(boolean value, String label) { if (!value) throw new AssertionError(label); checks++; }
    interface Attempt { void run() throws Exception; }
    static void rejects(Attempt work, String label) throws Exception {
        boolean failed = false; try { work.run(); } catch (IOException expected) { failed = true; }
        check(failed, label);
    }
    static JSONObject site(String key, String hash) throws Exception {
        return CatSubscriptionUpdateChecks.site(key, hash);
    }
    static String raw(JSONObject... sites) throws Exception {
        JSONArray list = new JSONArray(); for (JSONObject site : sites) list.put(site);
        return new JSONObject().put("sites", list).toString();
    }
    static final class Transport implements CatSubscriptionRepository.Transport {
        final Map<String,String> urls = new HashMap<>(), responses = new HashMap<>();
        final List<String> fetched = new ArrayList<>(), local = new ArrayList<>();
        String fail; Runnable onFetch;
        public String subscriptionAddress(String hash) { return urls.get(hash); }
        public String refreshInstalled(String hash) { local.add(hash); return responses.get(hash); }
        public String fetch(String address, String hash) throws Exception {
            fetched.add(hash);
            if (hash.equals(fail)) throw new IOException("synthetic later-bundle failure");
            if (onFetch != null) onFetch.run();
            return responses.get(hash);
        }
        public String importOrigin(String address) { return address; }
    }
    public static void main(String[] args) throws Exception {
        File directory = Files.createTempDirectory("cat-repository").toFile();
        Cms.Config before = Cms.parseConfig(raw(site("one", A), site("two", B)), "https://fixture.invalid/merged.json");
        String original = before.raw;
        Transport transport = new Transport();
        transport.urls.put(A, "https://fixture.invalid/a.js?opaque=synthetic%2Fkey");
        transport.urls.put(B, "https://fixture.invalid/b.js");
        transport.responses.put(A, raw(site("one", C)));
        transport.responses.put(B, raw(site("two", D)));
        CatSubscriptionRepository repository = new CatSubscriptionRepository(directory, transport);
        CatSubscriptionRepository.Prepared result = repository.prepare(before, before.origin, Arrays.asList(A, A, B), () -> { });
        check(result.bundles == 2 && result.remoteChecks == 2 && result.localRefreshes == 0, "deduplicated whole-bundle counters");
        check(transport.fetched.equals(Arrays.asList(A, B)) && transport.local.isEmpty(), "remote bundles prepared sequentially once");
        Set<String> found = new HashSet<>(); for (Cms.Site entry : result.config.sites) found.add(CatSubscriptionUpdate.hash(entry.api));
        check(found.contains(C) && found.contains(D) && !found.contains(A) && !found.contains(B), "actual merge replaces both selected bundle hashes");
        check(before.raw.equals(original), "prepare does not mutate original config model");
        check(!new File(directory, "config.json").exists(), "repository cannot persist partially prepared config");
        check(result.describe().contains("远端订阅检查：2") && !result.describe().contains("未检查远端"), "complete remote preparation keeps honest status");

        transport.fetched.clear(); transport.fail = B;
        rejects(() -> repository.prepare(before, before.origin, Arrays.asList(A, B), () -> { }), "later failure returns no prepared transaction");
        check(transport.fetched.equals(Arrays.asList(A, B)) && before.raw.equals(original), "later failure leaves original model intact");
        transport.fail = null; transport.fetched.clear();
        rejects(() -> repository.prepare(before, before.origin, Arrays.asList(A, "../escape"), () -> { }), "invalid scope rejected before transport");
        check(transport.fetched.isEmpty(), "invalid batch makes zero transport calls");
        rejects(() -> repository.prepare(before, before.origin, Collections.singletonList(C), () -> { }), "removed bundle rejected before transport");
        rejects(() -> repository.prepare(before, before.origin, Collections.emptyList(), () -> { }), "empty batch rejected");

        final boolean[] current = {true};
        transport.onFetch = () -> current[0] = false;
        rejects(() -> repository.prepare(before, before.origin, Arrays.asList(A, B), () -> {
            if (!current[0]) throw new InterruptedIOException("synthetic stale profile");
        }), "context checked after transport, including last-bundle response");
        check(transport.fetched.equals(Collections.singletonList(A)), "profile replacement stops remaining bundle requests");
        transport.onFetch = null; transport.fetched.clear();
        rejects(() -> repository.prepare(before, before.origin, Collections.singletonList(A), () -> {
            throw new InterruptedIOException("synthetic cancelled before prepare");
        }), "cancelled preparation rejected at entry");
        check(transport.fetched.isEmpty(), "entry cancellation makes zero transport calls");

        transport.urls.clear();
        transport.responses.put(A, raw(site("one", A))); transport.responses.put(B, raw(site("two", B)));
        result = repository.prepare(before, before.origin, Arrays.asList(A, B), () -> { });
        check(result.localRefreshes == 2 && result.remoteChecks == 0 && transport.local.equals(Arrays.asList(A, B)), "null URL metadata safely refreshes installed bundles");
        check(result.describe().contains("未检查远端服务包/规则更新"), "local-only preparation never claims remote rules updated");

        Cms.Config single = Cms.parseConfig(raw(site("one", A)), "https://fixture.invalid/own.js");
        transport.local.clear(); transport.fetched.clear();
        result = repository.prepare(single, single.origin, Collections.singletonList(A), () -> { });
        check(result.remoteChecks == 1 && transport.local.isEmpty(), "unambiguous legacy config recovers original source URL");
        Cms.Config multiple = Cms.parseConfig(raw(site("one", A), site("extra", A)), "https://fixture.invalid/own.js");
        transport.responses.put(A, raw(CatSubscriptionUpdateChecks.homepage(A)));
        rejects(() -> repository.prepare(multiple, multiple.origin, Collections.singletonList(A), () -> { }), "actual homepage collapse policy still rejects partial directory");
        System.out.println("ALL PASS CatSubscriptionRepositoryChecks: " + checks + "; actual parser/merge, synthetic transport only");
    }
}
