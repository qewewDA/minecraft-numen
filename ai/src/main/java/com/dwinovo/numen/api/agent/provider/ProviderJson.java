package com.dwinovo.numen.api.agent.provider;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.math.BigDecimal;

/** Shared JSON primitive helpers for provider stream and response parsing. */
final class ProviderJson {

    private ProviderJson() {}

    /** Read an integer field strictly; non-integers, overflows, and malformed values return 0. */
    static int intField(JsonObject o, String key) {
        return intField(o, key, 0);
    }

    /** Read an integer field strictly; non-integers, overflows, and malformed values return {@code fallback}. */
    static int intField(JsonObject o, String key, int fallback) {
        if (o == null) {
            return fallback;
        }
        JsonElement el = o.get(key);
        if (el == null || !el.isJsonPrimitive()) {
            return fallback;
        }
        var p = el.getAsJsonPrimitive();
        if (!p.isNumber() && !p.isString()) {
            return fallback;
        }
        String raw = p.getAsString().trim();
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ignored) {
            // Fall through to exact decimal parsing for exact integers like "1.0" or "1e2".
        }
        try {
            return new BigDecimal(raw).intValueExact();
        } catch (NumberFormatException | ArithmeticException ignored) {
            return fallback;
        }
    }
}
