package com.railradius.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RoundRidesTest {

    private static final long EVERY_DAY = -1L;

    // A search that goes on after its result (#187) trims the arena while the last round's rides wait to be boarded
    // from: they must keep their labels and point to them where the trim moved them
    @Test
    void ridesKeepTheLabelsTheyBoardedFromThroughATrim() {
        LabelArena labels = new LabelArena();
        labels.add(0, 0, 1, 10, LabelArena.NONE, EVERY_DAY);
        int first = labels.add(1, 0, 1, 20, LabelArena.NONE, EVERY_DAY);
        labels.add(2, 0, 1, 30, LabelArena.NONE, EVERY_DAY);
        int second = labels.add(3, 1, 2, 40, first, EVERY_DAY);
        RoundRides rides = new RoundRides();
        rides.add(0, second, 40, EVERY_DAY, 1);
        rides.add(5, LabelArena.NONE, 0, EVERY_DAY, 1);

        labels.startTrim();
        rides.keepBoardedFrom(labels);
        labels.trim();
        rides.remapBoardedFrom(labels);

        assertThat(labels.size()).isEqualTo(2);
        assertThat(labels.trip(rides.previous(0))).isEqualTo(3);
        assertThat(labels.trip(labels.previous(rides.previous(0)))).isEqualTo(1);
        assertThat(rides.previous(1)).isEqualTo(LabelArena.NONE);
    }
}
