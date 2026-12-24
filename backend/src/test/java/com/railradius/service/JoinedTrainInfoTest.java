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

    // SNCF's feed has the train number in its place, which the load drops
    @Test
    void aTrainWhoseLastPartHasNoDirectionShowsItsLastStation() {
        TripInfo towardsBorder = new TripInfo("EC 100", "Border", null);
        TripInfo withoutDirection = new TripInfo("100", null, null);

        assertThat(directionOf(towardsBorder, withoutDirection)).isEqualTo("Last Station");
        assertThat(directionOf(withoutDirection, towardsBorder)).isEqualTo("Border");
    }

    private static String directionOf(TripInfo first, TripInfo last) {
        return JoinedTrainInfo.of(List.of(first, last), List.of("100", "100"), "Last Station").headsign();
    }

    private static String operatorOf(String... operators) {
        List<TripInfo> parts = Arrays.stream(operators)
                .map(operator -> new TripInfo("EC 100", "Somewhere", operator)).toList();
        return JoinedTrainInfo.of(parts, parts.stream().map(part -> "100").toList(), "Somewhere").operator();
    }
}
