package com.dwinovo.numen.api.agent.llm;

import com.dwinovo.numen.api.agent.catalog.ThinkingLevel;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TokenSaverProfileTest {
    @Test
    void oldProfilesDefaultToBalancedAndNewChoicesSurviveEditingAndReloading() {
        ConnectionProfile legacy = ProviderLibrary.read("{}");
        assertEquals(1, legacy.tokenSaver());
        assertFalse(ProviderLibrary.write(legacy).contains("token_saver"));
        for (int saver : new int[]{0, 2}) {
            ConnectionProfile profile = legacy.withTokenSaver(saver).withBaseUrl("https://example.org")
                    .withApiKey("private").withThinking(ThinkingLevel.ADAPTIVE);
            String json = ProviderLibrary.write(profile);
            assertTrue(json.contains("token_saver"));
            assertFalse(json.contains("private"));
            ConnectionProfile read = ProviderLibrary.read(json);
            assertEquals(saver, read.tokenSaver());
            assertEquals(ThinkingLevel.ADAPTIVE, read.thinking());
        }
        assertEquals(0, legacy.withTokenSaver(-9).tokenSaver());
        assertEquals(2, legacy.withTokenSaver(9).tokenSaver());
    }
}
