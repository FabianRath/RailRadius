package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class IdSetTest {

    // Around the ends of words and pieces, and as far up as the planet's node IDs go
    private static final List<Long> IDS = List.of(13_000_000_000L, 1L, 63L, 64L, (1L << 19) - 1, 1L << 19);

    @Test
    void holdsWhatWasAddedInAnyOrderAndNothingElse() {
        IdSet.Builder builder = new IdSet.Builder();
        IDS.forEach(builder::add);
        builder.add(1);

        IdSet ids = builder.build();

        assertThat(IDS).allMatch(ids::contains);
        assertThat(List.of(0L, 2L, 65L, (1L << 19) + 1, 1L << 20, 14_000_000_000L)).noneMatch(ids::contains);
        assertThat(ids.isEmpty()).isFalse();
    }

    @Test
    void anEmptySetHoldsNothing() {
        IdSet ids = new IdSet.Builder().build();

        assertThat(ids.isEmpty()).isTrue();
        assertThat(ids.contains(1)).isFalse();
    }
}
