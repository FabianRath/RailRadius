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
        assertThat(operatorOf("DB Regio AG", "DB Regio AG Nord")).isEqualTo("DB Regio");
        assertThat(operatorOf("Phi Rail", null, "Chi Trains")).isEqualTo("Phi Rail / Chi Trains");
    }

    @Test
    void aSingleOperatorKeepsTheNameItsOtherTrainsShow() {
        assertThat(operatorOf("DB Fernverkehr AG", "DB Fernverkehr AG")).isEqualTo("DB Fernverkehr AG");
        assertThat(operatorOf(null, null)).isNull();
    }

    // SNCF's feed has the train number in its place, which the load drops; a journey then shows the last station
    @Test
    void aTrainWhoseLastPartHasNoDirectionHasNoneOfAnEarlierPart() {
        assertThat(JoinedTrainInfo.of(List.of(part("100", "Border", null, 600), part("100", null, null, 900)))
                .headsignUntil(900)).isNull();
        assertThat(JoinedTrainInfo.of(List.of(part("100", null, null, 600), part("100", "Border", null, 900)))
                .headsignUntil(900)).isEqualTo("Border");
    }

    private static String operatorOf(String... operators) {
        return JoinedTrainInfo.of(Arrays.stream(operators)
                .map(operator -> part("100", "Somewhere", operator, 0)).toList()).operator();
    }

    @Test
    void whoeverLeavesATrainBeforeItGoesOnAsAnotherSeesItsOwnDirection() {
        TripInfo info = JoinedTrainInfo.of(List.of(part(null, "City", null, 600),
                part(null, "Craigieburn", null, 900)));

        assertThat(info.headsignUntil(600)).isEqualTo("City");
        assertThat(info.headsignUntil(601)).isEqualTo("Craigieburn");
    }

    @Test
    void aTrainOfOneNumberIsHeadedForItsEndFromTheStart() {
        TripInfo info = JoinedTrainInfo.of(List.of(part("100", "Border", null, 600), part("100", "East", null, 900)));

        assertThat(info.headsignUntil(300)).isEqualTo("East");
    }

    @Test
    void ofSeveralPartsGoingOnAsOthersTheOneLeftFirstGivesTheDirection() {
        TripInfo info = JoinedTrainInfo.of(List.of(part(null, "City", null, 600), part(null, "Airport", null, 900),
                part(null, "Harbour", null, 1200)));

        assertThat(info.headsignUntil(600)).isEqualTo("City");
    }

    @Test
    void aPartWithoutADirectionThatGoesOnAsAnotherIsHeadedForItsLastStation() {
        TripInfo info = JoinedTrainInfo.of(List.of(part("100", null, null, 600), part("200", "East", null, 900)));

        assertThat(info.headsignUntil(600)).isEqualTo("Somewhere");
    }

    // The Danish feed has "383", the German one "RJ 383"
    @Test
    void aNumberIsShownWithTheCategoryThatOnlyOnePartGives() {
        assertThat(numberOf("383", "RJ 383")).isEqualTo("RJ 383");
        assertThat(numberOf("EC 150", "150")).isEqualTo("EC 150");
        assertThat(numberOf("RJ 383", "383")).isEqualTo("RJ 383");
        assertThat(numberOf("RJ 383", "rj 383")).isEqualTo("RJ 383");
        assertThat(numberOf("383", "383")).isEqualTo("383");
    }

    private static String numberOf(String... shown) {
        return JoinedTrainInfo.of(Arrays.stream(shown)
                .map(number -> new JoinedTrainInfo.Part(new TripInfo(number, "Somewhere", null), "one", "Somewhere", 0))
                .toList()).trainNumber();
    }

    private static JoinedTrainInfo.Part part(String number, String headsign, String operator, int endSeconds) {
        TripInfo info = new TripInfo(number == null ? null : "EC " + number, headsign, operator);
        return new JoinedTrainInfo.Part(info, number, "Somewhere", endSeconds);
    }
}
