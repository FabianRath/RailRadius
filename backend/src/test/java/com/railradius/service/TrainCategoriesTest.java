package com.railradius.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TrainCategoriesTest {

    private final TrainCategories categories = new TrainCategories();

    @Test
    void aSwedishOperatorsTrainTypesHaveTheirOwnBrands() {
        assertThat(categories.of("sweden", "SJ", 101, "421")).contains("SJ Snabbtåg");
        assertThat(categories.of("sweden", "SJ", 102, "421")).contains("SJ");
    }

    // Stockholm's numbers are lines, and each line has its brand
    @Test
    void stockholmsLinesAreShownWithTheirBrands() {
        assertThat(categories.of("sweden", "Storstockholms Lokaltrafik", 106, "43X")).contains("Pendeltåg");
        assertThat(categories.of("sweden", "Storstockholms Lokaltrafik", 106, "26")).contains("Saltsjöbanan");
        assertThat(categories.of("sweden", "Storstockholms Lokaltrafik", 106, "27")).contains("Roslagsbanan");
    }

    @Test
    void aFeedsOwnColumnIsReadWhereItHoldsTheCategory() {
        assertThat(categories.columnOf("france")).contains("trip_id");
        assertThat(categories.columnOf("estonia")).isEmpty();
    }
}
