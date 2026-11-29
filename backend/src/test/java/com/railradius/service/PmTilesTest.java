package com.railradius.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PmTilesTest {

    @Test
    void tileIdsFollowTheHilbertCurveAfterTheLowerZooms() {
        // The spec's examples
        assertThat(PmTiles.tileId(0, 0, 0)).isZero();
        assertThat(PmTiles.tileId(1, 0, 0)).isEqualTo(1);
        assertThat(PmTiles.tileId(1, 0, 1)).isEqualTo(2);
        assertThat(PmTiles.tileId(1, 1, 1)).isEqualTo(3);
        assertThat(PmTiles.tileId(1, 1, 0)).isEqualTo(4);
        assertThat(PmTiles.tileId(2, 0, 0)).isEqualTo(5);
        assertThat(PmTiles.tileId(12, 3423, 1763)).isEqualTo(19078479);
    }
}
