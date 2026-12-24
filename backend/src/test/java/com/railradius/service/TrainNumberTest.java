package com.railradius.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TrainNumberTest {

    @Test
    void theSameTrainHasTheSameNumberInEveryFeed() {
        assertThat(numberOf("ICE 105", "43")).isEqualTo("105");
        assertThat(numberOf("000105", "ICE")).isEqualTo("105");
        assertThat(numberOf("IC 28104/5 Zosia", "IC")).isEqualTo("28104");
    }

    @Test
    void aShortNumberIsATrainsOnlyInACategoryThatHasThem() {
        assertThat(numberOf("EC 99", "CH1")).isEqualTo("99");
        assertThat(numberOf("99", "EC")).isEqualTo("99");
        // The Czech feed's railjets; its "RJ" is RegioJet
        assertThat(numberOf("rj 55", "rj 55")).isEqualTo("55");
        assertThat(numberOf("000008", "S8")).isNull();
        assertThat(numberOf("5", "IC5")).isNull();
    }

    // The German feed gives two Czech trains of the lines CD 036 and CD 037 one number of its own making
    @Test
    void aNumberLongerThanAnyTrainsNamesNone() {
        assertThat(numberOf("1700007", "CD 037")).isNull();
        assertThat(numberOf("0001700007", "CD 037")).isNull();
        assertThat(numberOf("0000123456", "CD 037")).isEqualTo("123456");
    }

    @Test
    void partsToldApartByALetterAreDifferentTrains() {
        assertThat(numberOf("612B", "TGV")).isNotEqualTo(numberOf("612E", "TGV"));
    }

    @Test
    void aFeedWithoutNumbersMayHaveThemInTheHeadsignOrTheRouteName() {
        assertThat(TrainNumber.of(new TripInfo(null, "096221", null), "K200")).contains("96221");
        assertThat(numberOf(null, "EN 476 METROPOL")).isEqualTo("476");
        assertThat(numberOf(null, "R-E 10099")).isEqualTo("10099");
        assertThat(numberOf(null, "RE7")).isNull();
        assertThat(numberOf(null, "Bar - Podgorica")).isNull();
    }

    private static String numberOf(String trainNumber, String routeName) {
        return TrainNumber.of(new TripInfo(trainNumber, "Somewhere", null), routeName).orElse(null);
    }
}
