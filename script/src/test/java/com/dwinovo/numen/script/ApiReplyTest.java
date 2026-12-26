package com.dwinovo.numen.script;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiReplyTest {

    @Test
    void parseAcceptsValidRepliesAndNullOptionalStrings() {
        ApiReply.Parsed ok = ApiReply.parse("{\"ok\":true,\"stderr\":null,\"job\":null}");
        assertTrue(ok.ok());
        assertNull(ok.value());
        assertNull(ok.job());
        assertNull(ok.error());
        assertNull(ok.stderr());

        ApiReply.Parsed job = ApiReply.parse("{\"ok\":true,\"job\":\"t12\",\"stderr\":\"started\"}");
        assertTrue(job.ok());
        assertEquals("t12", job.job());
        assertEquals("started", job.stderr());

        ApiReply.Parsed failed = ApiReply.parse(
                "{\"ok\":false,\"stderr\":null,\"error\":{\"kind\":\"failed\",\"message\":\"boom\"}}");
        assertFalse(failed.ok());
        assertNull(failed.stderr());
        assertEquals(Map.of("kind", "failed", "message", "boom"), failed.error());
    }

    @Test
    void parseRejectsNullObjectAndNonObjectJson() {
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse((JsonObject) null));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("null"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("[]"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("123"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("not-json"));
    }

    @Test
    void parseRejectsNonBooleanOk() {
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":null}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":\"true\"}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":1}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":[]}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":{}}"));
    }

    @Test
    void parseRejectsWrongTypeStderrAndJob() {
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":true,\"stderr\":123}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":true,\"stderr\":true}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":true,\"stderr\":{}}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":true,\"stderr\":[]}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":true,\"job\":123}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":true,\"job\":false}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":true,\"job\":{}}"));
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse("{\"ok\":true,\"job\":[]}"));

        JsonObject badErrReply = new JsonObject();
        badErrReply.addProperty("ok", false);
        badErrReply.add("stderr", new JsonArray());
        JsonObject err = new JsonObject();
        err.addProperty("kind", "failed");
        err.addProperty("message", "boom");
        badErrReply.add("error", err);
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse(badErrReply));

        JsonObject nullErr = new JsonObject();
        nullErr.addProperty("ok", false);
        nullErr.add("error", JsonNull.INSTANCE);
        assertThrows(IllegalArgumentException.class, () -> ApiReply.parse(nullErr));
    }
}
