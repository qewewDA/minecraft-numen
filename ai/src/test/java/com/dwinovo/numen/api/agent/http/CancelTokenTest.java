package com.dwinovo.numen.api.agent.http;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CancelTokenTest {

    @Test
    void aThrowingListenerDoesNotBlockLaterListenersAndExceptionsAreSuppressed() {
        CancelToken token = new CancelToken();
        List<String> ran = new ArrayList<>();
        IllegalStateException first = new IllegalStateException("first");
        IllegalArgumentException second = new IllegalArgumentException("second");

        token.onCancel(() -> {
            ran.add("one");
            throw first;
        });
        token.onCancel(() -> ran.add("two"));
        token.onCancel(() -> {
            ran.add("three");
            throw second;
        });

        IllegalStateException thrown = assertThrows(IllegalStateException.class, token::cancel);

        assertSame(first, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(second, thrown.getSuppressed()[0]);
        assertEquals(List.of("one", "two", "three"), ran);
        assertTrue(token.isCancelled());
    }
}
