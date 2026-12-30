package com.railradius.service;

import org.slf4j.Logger;
import org.slf4j.helpers.MessageFormatter;

import java.util.ArrayList;
import java.util.List;

/**
 * What a feed's parse warned of, collected so that a load that takes the feed from disk can log it again
 * ({@link ParsedFeedCache}). The classes of the parse log their warnings and errors through {@link #warn} and
 * {@link #error}: one logged straight to a logger would be missing from the next load on ({@code FeedKeyTest}). A feed
 * is parsed on one thread.
 */
final class FeedWarnings {

    private static final ThreadLocal<FeedWarnings> CURRENT = new ThreadLocal<>();

    /** A warning with the name of the logger it went to. */
    record Warning(String logger, String message) {}

    private final List<Warning> warnings = new ArrayList<>();
    private boolean hasError;

    private FeedWarnings() {
    }

    /** Starts to collect what this thread warns of, until {@link #stop}. */
    static FeedWarnings collect() {
        FeedWarnings collected = new FeedWarnings();
        CURRENT.set(collected);
        return collected;
    }

    void stop() {
        CURRENT.remove();
    }

    static void warn(Logger log, String format, Object... arguments) {
        add(log, format, arguments);
        log.warn(format, arguments);
    }

    static void error(Logger log, String format, Object... arguments) {
        FeedWarnings current = CURRENT.get();
        if (current != null) current.hasError = true;
        add(log, format, arguments);
        log.error(format, arguments);
    }

    private static void add(Logger log, String format, Object[] arguments) {
        FeedWarnings current = CURRENT.get();
        if (current == null) return;
        current.warnings.add(new Warning(log.getName(),
                MessageFormatter.arrayFormat(format, arguments).getMessage()));
    }

    List<Warning> warnings() {
        return List.copyOf(warnings);
    }

    /** Whether an error was among them: the feed is then not what its zip holds. */
    boolean hasError() {
        return hasError;
    }
}
