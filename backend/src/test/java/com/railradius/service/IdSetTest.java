package com.railradius.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IdSetTest {

    @Test
    void idsBeyondOnePieceAreSortedAndKeptOnce() {
        IdSet.Builder builder = new IdSet.Builder();
        int count = (1 << 20) + 3;
        for (long id = count; id > 0; id--) builder.add(id);
        builder.add(1);

        IdSet ids = builder.build();

        assertThat(ids.size()).isEqualTo(count);
        assertThat(ids.get(0)).isEqualTo(1);
        assertThat(ids.get(count - 1)).isEqualTo(count);
    }
}
