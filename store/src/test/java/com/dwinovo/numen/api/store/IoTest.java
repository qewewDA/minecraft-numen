package com.dwinovo.numen.api.store;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IoTest {

    @Test
    void readCompletesExceptionallyWhenJobThrowsError() {
        Io io = Io.direct(e -> { });
        AssertionError boom = new AssertionError("boom");

        CompletableFuture<String> future = io.read(() -> {
            throw boom;
        });

        ExecutionException failed = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        assertSame(boom, failed.getCause());
    }
}
