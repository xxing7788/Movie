package com.pilipala.marcomovie;

import java.io.File;
import java.io.IOException;
import java.util.*;

/** Whole-bundle preparation only. UI and ConfigStore's sequenced commit stay outside this boundary. */
final class CatSubscriptionRepository {
    interface Transport {
        String subscriptionAddress(String hash);
        String refreshInstalled(String hash) throws Exception;
        String fetch(String address, String previousHash) throws Exception;
        String importOrigin(String address);
    }

    interface Checkpoint { void check() throws IOException; }

    static final class Prepared {
        final Cms.Config config;
        final CatSubscriptionUpdate.Summary summary;
        final int bundles, remoteChecks, localRefreshes;
        Prepared(Cms.Config config, CatSubscriptionUpdate.Summary summary,
                int bundles, int remoteChecks, int localRefreshes) {
            this.config = config;
            this.summary = summary;
            this.bundles = bundles;
            this.remoteChecks = remoteChecks;
            this.localRefreshes = localRefreshes;
        }
        String describe() {
            return "猫源目录刷新结果（" + bundles + " 个服务包）\n" + summary.describe()
                    + "\n远端订阅检查：" + remoteChecks + " 份；仅本地目录重读：" + localRefreshes + " 份。"
                    + (localRefreshes > 0
                    ? "\n注意：部分旧配置未保存原订阅地址，未检查远端服务包/规则更新；本地刷新不等于已完成远端更新。"
                    : "\n已重新读取已保存的订阅，并更新其完整片源目录及直播配置。");
        }
    }

    private final File directory;
    private final Transport transport;
    CatSubscriptionRepository(File directory, Transport transport) {
        this.directory = directory;
        this.transport = transport;
    }

    Prepared prepare(Cms.Config before, String origin, Collection<String> requested, Checkpoint guard)
            throws Exception {
        guard.check();
        LinkedHashSet<String> hashes = new LinkedHashSet<>(requested);
        if (before == null || hashes.isEmpty()) throw new IOException("当前没有需要更新的猫源");
        for (String hash : hashes) {
            boolean present = false;
            if (hash != null && hash.matches("[a-f0-9]{64}"))
                for (Cms.Site site : before.sites)
                    if (hash.equals(CatSubscriptionUpdate.hash(site.api))) present = true;
            if (!present) throw new IOException("当前猫源已变化，请重新打开更新面板");
        }
        Cms.Config prepared = before;
        Set<String> newHashes = new LinkedHashSet<>();
        List<Cms.Config> history = null;
        int remote = 0, local = 0;
        for (String hash : hashes) {
            guard.check();
            String remembered = transport.subscriptionAddress(hash);
            if (remembered == null) remembered = "";
            String address = remembered.trim();
            if (!Cms.isHttp(address)) {
                if (history == null) history = historicalConfigs(before, guard);
                address = CatSubscriptionUpdate.originalAddress(hash, remembered, history);
            }
            guard.check();
            boolean installedOnly = address.isEmpty();
            String raw = installedOnly ? transport.refreshInstalled(hash) : transport.fetch(address, hash);
            // A last-bundle response can also arrive after a profile/config replacement.
            guard.check();
            Cms.Config incoming = Cms.parseConfig(raw, installedOnly ? origin : transport.importOrigin(address));
            prepared = Cms.parseConfig(CatSubscriptionUpdate.replace(prepared, incoming, hash), origin);
            for (Cms.Site site : incoming.sites) {
                String fresh = CatSubscriptionUpdate.hash(site.api);
                if (!fresh.isEmpty()) newHashes.add(fresh);
            }
            if (installedOnly) local++; else remote++;
        }
        guard.check();
        return new Prepared(prepared,
                CatSubscriptionUpdate.summarize(before, prepared, hashes, newHashes), hashes.size(), remote, local);
    }

    private List<Cms.Config> historicalConfigs(Cms.Config before, Checkpoint guard) throws IOException {
        List<Cms.Config> saved = new ArrayList<>(); saved.add(before);
        ConfigLibrary library;
        List<ConfigLibrary.Entry> entries;
        try { library = new ConfigLibrary(directory); entries = library.entries(); }
        catch (Exception unavailable) { return saved; }
        for (ConfigLibrary.Entry entry : entries) {
            guard.check();
            try { saved.add(Cms.parseConfig(library.raw(entry), entry.origin)); }
            catch (Exception invalid) { /* One damaged historical record is optional. */ }
        }
        return saved;
    }
}
