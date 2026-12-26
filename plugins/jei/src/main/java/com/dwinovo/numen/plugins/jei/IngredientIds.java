package com.dwinovo.numen.plugins.jei;

/** 同一路径可能同时存在于多个模组，只有原版输入才可省略命名空间。 */
final class IngredientIds {
    private IngredientIds() {}

    static String label(String namespace, String path, boolean full) {
        return !full && "minecraft".equals(namespace) ? path : namespace + ":" + path;
    }

    /** 一格至多列八个不同的选项。 */
    static String slot(java.util.stream.Stream<String> options) {
        var labels = options.filter(s -> !s.isBlank()).distinct().limit(9).toList();
        if (labels.isEmpty()) return "";
        if (labels.size() == 1) return labels.get(0);
        return "(" + String.join(" or ", labels.subList(0, Math.min(8, labels.size())))
                + (labels.size() > 8 ? " or more" : "") + ")";
    }
}
