package com.dwinovo.numen.api.agent.http;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuotaExhaustedTest {

    @Test
    void transientRateLimitMentioningBillingIsStillRetryable() {
        String body = "{\"error\":{\"message\":\"Rate limit reached. Visit https://example.com/settings/billing to upgrade.\","
                + "\"type\":\"rate_limit_error\",\"code\":\"rate_limit_exceeded\"}}";
        assertFalse(QuotaExhausted.is(body));
        assertFalse(QuotaExhausted.is(new LlmHttpException(429, body, "example.com")));
        assertFalse(QuotaExhausted.is("Too many requests; see billing docs for tier limits"));
    }

    @Test
    void explicitBillingAndQuotaFailuresAreNotRetryable() {
        assertTrue(QuotaExhausted.is(new LlmHttpException(402, "payment required", "example.com")));
        assertTrue(QuotaExhausted.is("{\"error\":{\"type\":\"insufficient_quota\",\"message\":\"You exceeded your current quota\"}}"));
        assertTrue(QuotaExhausted.is("{\"error\":{\"code\":\"billing_not_active\",\"message\":\"Account disabled\"}}"));
        assertTrue(QuotaExhausted.is("{\"error\":{\"message\":\"Billing hard limit has been reached\"}}"));
        assertTrue(QuotaExhausted.is("{\"error\":{\"code\":\"billing_hard_limit_reached\"}}"));
        assertTrue(QuotaExhausted.is("{\"error\":{\"code\":\"1308\",\"message\":\"usage limit\"}}"));
        assertTrue(QuotaExhausted.is("{\"error\":{\"code\":1308,\"message\":\"usage limit\"}}"));
        assertTrue(QuotaExhausted.is("{\"error\":{\"message\":\"quota exceeded\"}}"));
        assertTrue(QuotaExhausted.is("Your billing hard limit was reached"));
    }

    @Test
    void unrelatedJsonFieldsAreNotMatchedAsQuotaErrors() {
        String body = "{\"error\":{\"message\":\"temporary overload\",\"type\":\"server_error\"},"
                + "\"doc_url\":\"https://example.com/errors/insufficient_quota\"}";
        assertFalse(QuotaExhausted.is(body));
    }
}
