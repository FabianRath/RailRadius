package com.railradius.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TrainNameRulesTest {

    private final TrainNameRules rules = new TrainNameRules();

    @Test
    void aFeedsInternalCodesLeaveTheName() {
        assertThat(rules.name("italy", "0083_FR")).isEqualTo("FR");
        assertThat(rules.name("japan", "10017414")).isNull();
        assertThat(rules.name("slovenia", "SŽ Z01 1636718 0 (68181)")).isEqualTo("68181");
        assertThat(rules.number("italy-trenord", "RE_11 - 2153")).isEqualTo("2153");
    }

    @Test
    void theFrenchTripIdGivesTheBrand() {
        assertThat(rules.category("france", "OCESN12100F1187_F:OUI:FR:Line::x")).isEqualTo("TGV INOUI");
        assertThat(rules.category("france", "OCESN34511R1187_R:CTE:FR:Line::x")).isEqualTo("Car TER");
        assertThat(rules.category("france", "OCE1")).isNull();
    }

    @Test
    void aRouteAsHeadsignCountsAsNone() {
        assertThat(rules.headsign("great-britain", "London Waterloo to Woking")).isNull();
        assertThat(rules.headsign("go-transit", "LW - Union Station GO")).isEqualTo("Union Station GO");
    }

    @Test
    void anotherFeedKeepsItsNames() {
        assertThat(rules.name("germany", "RB10")).isEqualTo("RB10");
        assertThat(rules.name("germany", null)).isNull();
    }
}
