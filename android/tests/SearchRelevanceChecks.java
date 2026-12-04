package com.pilipala.marcomovie;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Synthetic source recommendations, real title/pinyin policy and real paging transactions. */
public final class SearchRelevanceChecks {
    static int checks;

    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }

    static Cms.Video video(String id, String title) {
        Cms.Video v = new Cms.Video();
        v.id = id;
        v.title = title;
        return v;
    }

    static Cms.Listing page(int number, Cms.Video... videos) {
        Cms.Listing p = new Cms.Listing();
        p.page = number;
        p.pageCount = 3;
        p.videos.addAll(Arrays.asList(videos));
        return p;
    }

    static void direct() throws Exception {
        List<Cms.Video> found = SearchVariants.run(
                "三体", Collections.singletonList("三体"),
                t -> SearchTitleMatch.matches(t, "三体", null),
                t -> Arrays.asList(video("noise", "无关的热播推荐"), video("ok", "三体")));
        check(found.size() == 1 && found.get(0).id.equals("ok"),
                "original query must reject unrelated source recommendations");
    }

    static void paging() throws Exception {
        SearchVariants.Match match = t -> SearchTitleMatch.matches(t, "三体", null);
        TvSearchPages pages = TvSearchPages.first("三体", Collections.singletonList("三体"), match,
                (t, p) -> page(1, video("first", "三体")));
        pages = pages.next(match, (t, p) -> page(2,
                video("noise", "不相干的新片"), video("next", "三体 第二季")));
        check(pages.videos.size() == 2 && pages.videos.get(1).id.equals("next"),
                "next page must reject unrelated direct-query results too");
        check(pages.cursors.get(0).page == 2, "filtered next page still advances its cursor");
        pages = pages.next(match, (t, p) -> page(3, video("noise3", "另一个无关推荐")));
        check(pages.videos.size() == 2 && !pages.hasMore(),
                "all-unrelated last page stays empty without an endless pagination loop");
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 1 && args[1].equals("--baseline-direct")) { direct(); return; }
        if (args.length > 1 && args[1].equals("--baseline-page")) { paging(); return; }
        Path assets = Paths.get(args[0], "android/src/main/assets/search");
        PhoneticSearchIndex index = new PhoneticSearchIndex(
                Files.newInputStream(assets.resolve("pinyin-characters.tsv")),
                Files.newInputStream(assets.resolve("pinyin-phrases.dict.yaml")),
                Files.newInputStream(assets.resolve("title-phrases.txt")));
        index.learn("可能的爱");
        check(!SearchTitleMatch.matches("流浪地球", "三体", index), "Chinese query rejects unrelated title");
        check(SearchTitleMatch.matches("三体（国语版）", "三体", index), "Chinese partial title is retained");
        check(SearchTitleMatch.matches("可能的爱", "knda", index), "knda still matches 可能的爱");
        check(SearchTitleMatch.matches("可能的爱", "KENENGDEAI", index), "full pinyin is case insensitive");
        check(!SearchTitleMatch.matches("三体", "knda", index), "initials reject unrelated title");
        check(SearchTitleMatch.matches("Ｄｕｎｅ：Part Two", "dune", null), "Unicode width and punctuation are normalized");
        check(!SearchTitleMatch.matches("Alien", "dune", null), "unavailable index never accepts arbitrary English result");
        check(SearchTitleMatch.matches("三体 3D", "三体3d", index), "mixed Chinese/Latin query retains literal matching");
        check(!SearchTitleMatch.matches("其他3D", "三体3d", index), "mixed query is not automatically accepted");
        check(SearchTitleMatch.matches("斗罗大陆Ⅱ绝世唐门", "斗罗大陆2", index), "Unicode Roman sequel survives filtering");
        check(SearchTitleMatch.matches("庆余年 第二季", "庆余年2", index), "Chinese season spelling survives filtering");
        check(SearchTitleMatch.matches("斗罗大陆二", "斗罗大陆2", index), "short Chinese sequel spelling survives filtering");
        check(!SearchTitleMatch.matches("斗破苍穹", "斗罗大陆2", index), "sequel query rejects unrelated series");
        check(SearchTitleMatch.matches("1917", "1917", null), "numeric film title remains searchable");
        check(!SearchTitleMatch.matches("无关", "", index)
                        && !SearchTitleMatch.matches(null, "三体", index)
                        && !SearchTitleMatch.matches("三体", null, index), "empty/null query and missing title fail closed");
        check(!SearchTitleMatch.matches("无关推荐", "-- ' ’", index),
                "punctuation-only input cannot become an empty phonetic wildcard");
        direct();
        List<Cms.Video> sequel = SearchVariants.run("斗罗大陆2", SearchVariants.sequelVariants("斗罗大陆2"),
                t -> SearchTitleMatch.matches(t, "斗罗大陆2", index),
                t -> Arrays.asList(video("noise", "无关推荐"), video("ok", "斗罗大陆第二季")));
        check(sequel.size() == 1 && sequel.get(0).id.equals("ok"), "every sequel request applies the same relevance filter");
        List<Cms.Video> rejected = SearchVariants.run("三体", Arrays.asList("三体", "其他写法"),
                t -> false, t -> Collections.singletonList(video("n", "三体")));
        check(rejected.isEmpty(), "matcher is authoritative even for the original request term");
        AtomicInteger attempts = new AtomicInteger();
        List<Cms.Video> expanded = SearchVariants.run("knda", Arrays.asList("knda", "可能的爱"),
                t -> SearchTitleMatch.matches(t, "knda", index), t -> {
                    attempts.incrementAndGet();
                    return t.equals("knda") ? Collections.singletonList(video("n", "无关推荐"))
                            : Arrays.asList(video("wrong", "无关推荐"), video("ok", "可能的爱"));
                });
        check(attempts.get() == 2 && expanded.size() == 1 && expanded.get(0).title.equals("可能的爱"),
                "unrelated literal response cannot suppress the useful pinyin expansion");
        List<Cms.Video> duplicate = SearchVariants.run("三体", Collections.singletonList("三体"),
                t -> SearchTitleMatch.matches(t, "三体", index),
                t -> Arrays.asList(video("same", "无关推荐"), video("same", "三体")));
        check(duplicate.size() == 1 && duplicate.get(0).title.equals("三体"),
                "unrelated duplicate id cannot hide a later matching title");
        TvSearchPages first = TvSearchPages.first("三体", Collections.singletonList("三体"),
                t -> SearchTitleMatch.matches(t, "三体", index),
                (t, p) -> page(1, video("n", "无关推荐")));
        check(first.videos.isEmpty() && first.hasMore(), "filtered first page retains advertised later pages");
        first = first.next(t -> SearchTitleMatch.matches(t, "三体", index),
                (t, p) -> page(2, video("ok", "三体")));
        check(first.videos.size() == 1, "matching later page remains reachable after irrelevant first page");
        paging();
        System.out.println("ALL PASS SearchRelevanceChecks: " + checks + " checks; synthetic sources only");
    }
}
