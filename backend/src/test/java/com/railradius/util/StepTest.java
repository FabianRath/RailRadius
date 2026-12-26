package com.railradius.util;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class StepTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    void whoeverWaitsGetsTheResultOrWhatTheWorkEndedWith() {
        OutOfMemoryError full = new OutOfMemoryError("made");

        assertThat(Step.start("works", () -> "done").join()).isEqualTo("done");
        assertThat(Step.of(null).join()).isNull();
        assertThatThrownBy(() -> Step.start("fails", () -> {
            throw full;
        }).join()).isSameAs(full);
    }

    /** As one that runs out of memory before it gets to the work, or while it says how that ended. */
    @Test
    void aThreadThatEndsWithoutAWordLeavesNobodyWaiting() throws InterruptedException {
        Step<String> step = new Step<>(() -> "never run");
        Thread dead = Thread.ofPlatform().start(() -> { });
        dead.join();
        step.setRunner(dead);

        assertTimeoutPreemptively(TIMEOUT, () -> assertThatThrownBy(step::join)
                .hasMessage("A thread ended without finishing its step"));
    }

    @Test
    void anInterruptDoesNotEndTheWaitButIsKept() {
        Step<String> slow = Step.start("slow", () -> {
            Thread.sleep(100);
            return "done";
        });
        Thread.currentThread().interrupt();

        assertThat(slow.join()).isEqualTo("done");
        assertThat(Thread.interrupted()).isTrue();
    }
}
