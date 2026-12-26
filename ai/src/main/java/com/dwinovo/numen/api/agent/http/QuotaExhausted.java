package com.dwinovo.numen.api.agent.http;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 服务商说"账户的余额或额度用完了"的那些话(照 pi 的 {@code NON_RETRYABLE_PROVIDER_LIMIT_ERROR_PATTERN} 收的那一份)。
 * 这是账户的状态,不是一时的拥堵:有的厂家借用 429(OpenAI 的 {@code insufficient_quota}),重试只会原样再被拒一次,
 * 所以认出来就不重试,把原话交给主人。
 */
public final class QuotaExhausted {

    private QuotaExhausted() {}

    private static final List<Pattern> EXHAUSTED = List.of(
            p("GoUsageLimitError"),                                          // OpenCode Go 订阅的额度
            p("FreeUsageLimitError"),                                        // OpenCode 免费档的额度
            p("Monthly usage limit reached"),                                // OpenCode Go 月额度
            p("available balance"),                                          // OpenCode Go:额度用完后让用余额
            p("insufficient_quota"),                                         // OpenAI 的额度/账单错误码
            p("out of budget"),
            p("quota exceeded"),
            p("billing_not_active"),                                         // OpenAI: 账户账单未激活
            p("billing[_ ]hard[_ ]limit"),                                   // OpenAI: 触及账单硬上限
            p("billing[_ ]limit"),                                           // 通用账单上限
            p("credit balance is too low"),
            p("insufficient[_ ]credits?"));

    private static final Pattern ZHIPU_QUOTA_CODE = p("\"code\"\\s*:\\s*\"?1308(?![0-9])"); // 智谱 / Z.ai:套餐额度用完
    private static final List<String> JSON_ERROR_FIELDS = List.of("code", "type", "name", "message", "detail");

    private static Pattern p(String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
    }

    /** 这次失败是不是账户没钱或额度用完:HTTP 402(Payment Required)一律算,其余看厂家的原话。 */
    public static boolean is(LlmHttpException failure) {
        if (failure.statusCode() == 402) {
            return true;
        }
        return is(failure.responseBody());
    }

    /** 厂家的这句话(或整个错误体)是不是在说余额或额度用完。 */
    public static boolean is(String providerWords) {
        if (providerWords == null || providerWords.isBlank()) {
            return false;
        }
        // JSON 错误体只看结构化的错误字段,避免 doc URL 或帮助文案里提到 billing 误判为欠费。
        try {
            JsonElement parsed = JsonParser.parseString(providerWords);
            if (parsed.isJsonObject()) {
                return matchesJsonObject(parsed.getAsJsonObject());
            }
        } catch (RuntimeException ignored) {
            // 非 JSON 错误体按纯文本匹配。
        }
        return ZHIPU_QUOTA_CODE.matcher(providerWords).find() || matchesAny(providerWords);
    }

    private static boolean matchesJsonObject(JsonObject root) {
        List<String> fields = new ArrayList<>();
        collectFields(root, fields);
        JsonElement error = root.get("error");
        if (error != null) {
            if (error.isJsonObject()) {
                collectFields(error.getAsJsonObject(), fields);
            } else if (error.isJsonPrimitive()) {
                fields.add(error.getAsString());
            }
        }
        for (String value : fields) {
            if (matchesAny(value)) {
                return true;
            }
        }
        return isQuotaCode(root.get("code"))
                || (error != null && error.isJsonObject() && isQuotaCode(error.getAsJsonObject().get("code")));
    }

    private static void collectFields(JsonObject obj, List<String> into) {
        for (String key : JSON_ERROR_FIELDS) {
            JsonElement el = obj.get(key);
            if (el != null && el.isJsonPrimitive()) {
                into.add(el.getAsString());
            }
        }
    }

    private static boolean isQuotaCode(JsonElement code) {
        return code != null && code.isJsonPrimitive() && "1308".equals(code.getAsString());
    }

    private static boolean matchesAny(String text) {
        for (Pattern exhausted : EXHAUSTED) {
            if (exhausted.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }
}
