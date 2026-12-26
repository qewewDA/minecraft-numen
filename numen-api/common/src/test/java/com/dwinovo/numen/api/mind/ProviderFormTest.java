package com.dwinovo.numen.api.mind;

import com.dwinovo.numen.api.agent.llm.ModelCatalog;
import com.dwinovo.numen.api.home.Home;
import com.dwinovo.numen.api.keys.Keychain;
import com.dwinovo.numen.api.keys.Keys;
import com.dwinovo.numen.api.store.Io;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderFormTest {

    @TempDir
    Path dir;

    @Test
    void checkConvertsSynchronousRuntimeExceptionIntoFailedState() {
        JsonObject result = ProviderForm.runCheck(() -> {
            throw new IllegalStateException("broken request assembly");
        }).join();

        assertEquals(ProviderForm.STATE_FAILED, result.get("state").getAsString());
        assertTrue(result.has("cause"));
        assertTrue(result.get("cause").isJsonObject());
    }

    @Test
    void checkReturnsNeedKeyAndNeedUrlBeforeCallingClient() {
        Io io = Io.direct(e -> {
            throw e;
        });
        Keys keys = new Keys(new Keychain(new Home(dir.resolve("keys"), io)));
        ModelCatalog catalog = new ModelCatalog(() -> "");

        JsonObject noKey = new JsonObject();
        JsonObject draft = new JsonObject();
        draft.addProperty("provider", "custom-no-url");
        draft.addProperty("model", "m");
        noKey.add("draft", draft);

        CompletableFuture<JsonObject> missingKey = ProviderForm.check(catalog, keys, noKey);
        assertEquals(ProviderForm.STATE_NEED_KEY, missingKey.join().get("state").getAsString());

        JsonObject noUrl = noKey.deepCopy();
        noUrl.addProperty("key", "sk-test");
        CompletableFuture<JsonObject> missingUrl = ProviderForm.check(catalog, keys, noUrl);
        assertEquals(ProviderForm.STATE_NEED_URL, missingUrl.join().get("state").getAsString());
    }
}
