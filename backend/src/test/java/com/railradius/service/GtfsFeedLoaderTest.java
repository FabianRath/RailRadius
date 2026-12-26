package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What fails a whole load and what only leaves a feed out. */
class GtfsFeedLoaderTest {

    @Test
    void runningOutOfMemoryFailsTheLoadAlsoWhereClosingAStreamHidesIt() {
        OutOfMemoryError full = new OutOfMemoryError("Java heap space");
        InputStream failing = new InputStream() {
            @Override
            public int read() {
                throw full;
            }

            // The JVM throws one and the same error again and again once the heap is full
            @Override
            public void close() {
                throw full;
            }
        };

        assertThatThrownBy(() -> {
            try (failing) {
                failing.read();
            } catch (Exception hidden) {
                GtfsFeedLoader.throwErrorBehind(new IllegalStateException(hidden));
            }
        }).isSameAs(full);
    }

    @Test
    void aDamagedFeedDoesNotFailTheLoad() {
        assertThatCode(() -> GtfsFeedLoader.throwErrorBehind(new UncheckedIOException(new IOException("damaged"))))
                .doesNotThrowAnyException();
    }
}
