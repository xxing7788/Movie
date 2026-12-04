package com.pilipala.marcomovie;

import java.text.Normalizer;

/** Source search responses are untrusted recommendations until their titles match the query. */
final class SearchTitleMatch {
    private SearchTitleMatch() {}

    static boolean matches(String title, String query, PhoneticSearchIndex index) {
        if (title == null || query == null) return false;
        String normalizedQuery = Normalizer.normalize(query, Normalizer.Form.NFKC).trim();
        if (normalizedQuery.isEmpty()) return false;
        String titleKey = SearchVariants.canonicalSearchKey(
                Normalizer.normalize(title, Normalizer.Form.NFKC));
        for (String term : SearchVariants.sequelVariants(normalizedQuery)) {
            String key = SearchVariants.canonicalSearchKey(term);
            if (!key.isEmpty() && titleKey.contains(key)) return true;
        }
        // Keep initials/full-pinyin input, but never fail open while the index is unavailable.
        return index != null
                && normalizedQuery.matches("[A-Za-z0-9üÜ'’ -]+")
                && !PhoneticSearchIndex.normalize(normalizedQuery).isEmpty()
                && index.matches(title, normalizedQuery);
    }
}
