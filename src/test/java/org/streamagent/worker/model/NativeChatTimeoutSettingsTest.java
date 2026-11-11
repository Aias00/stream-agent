package org.streamagent.worker.model;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.ModelSettings;

class NativeChatTimeoutSettingsTest {
    @Test
    void nativeChatTimeoutsAreConfigurableAndBounded() {
        var settings = new ModelSettings();
        assertEquals(60, settings.getChatFirstSeconds());
        assertEquals(60, settings.getChatIdleSeconds());
        settings.setChatFirstSeconds(90);
        settings.setChatIdleSeconds(120);
        assertEquals(90, settings.getChatFirstSeconds());
        assertEquals(120, settings.getChatIdleSeconds());
        assertThrows(IllegalArgumentException.class, () -> settings.setChatIdleSeconds(0));
        assertThrows(IllegalArgumentException.class, () -> settings.setChatFirstSeconds(601));
    }
}
