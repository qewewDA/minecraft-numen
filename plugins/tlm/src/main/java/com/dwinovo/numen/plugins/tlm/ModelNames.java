package com.dwinovo.numen.plugins.tlm;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

final class ModelNames {
    private static final Pattern FORMAT = Pattern.compile("§[0-9A-FK-ORXa-fk-orx]");
    private ModelNames() {}

    static String key(String text) {
        if (text == null) return "";
        String clean = FORMAT.matcher(text).replaceAll("");
        return Normalizer.normalize(clean, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
    }

    static SkinApi.Matches page(java.util.List<SkinApi.Model> entries, int offset) {
        var byId = new java.util.TreeMap<String, SkinApi.Model>();
        for (var entry : entries) {
            String label = entry.name() == null ? entry.id() : entry.name();
            String pack = entry.pack() == null ? "" : entry.pack();
            byId.putIfAbsent(entry.id(), new SkinApi.Model(entry.id(), label, pack));
        }
        var records = byId.values().stream().skip(offset).limit(32).toList();
        int end = Math.min(offset, byId.size()) + records.size();
        return new SkinApi.Matches(records, byId.size(),
                end < byId.size() ? java.util.Optional.of(end) : java.util.Optional.empty());
    }
}
