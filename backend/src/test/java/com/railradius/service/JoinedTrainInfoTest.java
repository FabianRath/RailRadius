package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class JoinedTrainInfoTest {

    @Test
    void severalOperatorsAreShownByTheirShortNamesOnceEach() {
        assertThat(operatorOf("SBB (Schweizerische Bundesbahnen SBB)", "OEBB Personenverkehr AG Kundenservice",
                "Österreichische Bundesbahnen", "DB Fernverkehr AG")).isEqualTo("SBB / ÖBB / DB Fernverkehr");
        assertThat(operatorOf("Phi Rail", null, "Chi Trains")).isEqualTo("Phi Rail / Chi Trains");
    }

    @Test
    void aSingleOperatorKeepsTheNameItsOtherTrainsShow() {
        assertThat(operatorOf("DB Fernverkehr AG", "DB Fernverkehr AG")).isEqualTo("DB Fernverkehr AG");
        assertThat(operatorOf(null, null)).isNull();
    }

    private static String operatorOf(String... operators) {
        List<TripInfo> parts = Arrays.stream(operators)
                .map(operator -> new TripInfo("EC 100", "Somewhere", operator)).toList();
        return JoinedTrainInfo.of(parts, parts.stream().map(part -> "100").toList(), "Somewhere").operator();
    }
}
