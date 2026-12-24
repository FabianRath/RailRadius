package com.railradius.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TrainNameRulesTest {

    private final TrainNameRules rules = new TrainNameRules();

    @Test
    void aFeedsInternalCodesLeaveTheName() {
        assertThat(rules.name("italy", "0083_FR")).isEqualTo("FR");
        assertThat(rules.name("japan", "10017414")).isNull();
        assertThat(rules.name("slovenia", "SŽ Z01 1636718 0 (68181)")).isNull();
        assertThat(rules.number("italy-trenord", "RE_11 - 2153")).isEqualTo("2153");
    }

    @Test
    void theFrenchTripIdGivesTheBrand() {
        assertThat(rules.category("france", "OCESN12100F1187_F:OUI:FR:Line::x")).isEqualTo("TGV INOUI");
        assertThat(rules.category("france", "OCESN34511R1187_R:CTE:FR:Line::x")).isEqualTo("Car TER");
        assertThat(rules.category("france", "OCESN4091F1187_F:TRN:FR:Line::x")).isEqualTo("OUIGO");
        assertThat(rules.category("france", "OCE1")).isNull();
    }

    @Test
    void aRouteNameGivesTheDirectionWhereTheFeedCutsTheTrainOff() {
        assertThat(rules.direction("trenitalia-france", "Paris-Gare-de-Lyon/Milano Centrale"))
                .isEqualTo("Milano Centrale");
        assertThat(rules.direction("trenitalia-france", "Paris-Gare-de-Lyon/Lyon-Perrache-Voyageurs")).isNull();
        assertThat(rules.direction("croatia", "Rijeka - Zagreb Glavni kolodvor")).isNull();
    }

    @Test
    void aRouteAsHeadsignCountsAsNone() {
        assertThat(rules.headsign("great-britain", "London Waterloo to Woking")).isNull();
        assertThat(rules.headsign("go-transit", "LW - Union Station GO")).isEqualTo("Union Station GO");
    }

    @Test
    void aParisTrainShowsItsNetworkAndLineWithoutItsMissionCode() {
        assertThat(rules.name("france-idf", "B")).isEqualTo("RER B");
        assertThat(rules.name("france-idf", "H")).isEqualTo("Transilien H");
        assertThat(rules.number("france-idf", "EEVE01")).isNull();
        assertThat(rules.number("france-idf", "129600-129601")).isNull();
        assertThat(rules.headsign("france-idf", "EEVE")).isNull();
    }

    @Test
    void aParisTerKeepsItsNumberAndDirection() {
        assertThat(rules.name("france-idf", "TER")).isEqualTo("TER");
        assertThat(rules.number("france-idf", "860617")).isEqualTo("860617");
        assertThat(rules.headsign("france-idf", "Chartres")).isEqualTo("Chartres");
    }

    @Test
    void aBrandReplacesARouteCode() {
        assertThat(rules.name("france-trsi", "SUD_IV15")).isEqualTo("ZOU!");
        assertThat(rules.operator("france-trsi", "TransDev RAIL_5241")).isEqualTo("Transdev");
        assertThat(rules.name("spain-iryo", "Madrid – Sevilla")).isEqualTo("iryo");
    }

    @Test
    void aBudapestSuburbanTrainKeepsItsLineAndItsBareNumber() {
        assertThat(rules.name("hungary-hev", "H8")).isEqualTo("H8");
        assertThat(rules.name("hungary-hev", "HÉV H1201/H1231")).isEqualTo("H8");
        assertThat(rules.number("hungary-hev", "HÉV H7049")).isEqualTo("7049");
    }

    @Test
    void aCopenhagenSTrainShowsItsLineOnly() {
        assertThat(rules.name("denmark", "Bx")).isEqualTo("S-tog Bx");
        assertThat(rules.number("denmark", "611215")).isNull();
        assertThat(rules.number("denmark", "005701")).isEqualTo("005701");
    }

    @Test
    void anotherFeedKeepsItsNames() {
        assertThat(rules.name("germany", "RB10")).isEqualTo("RB10");
        assertThat(rules.name("germany", null)).isNull();
    }
}
