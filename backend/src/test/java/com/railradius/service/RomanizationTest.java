package com.railradius.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RomanizationTest {

    @Test
    void cyrillicFollowsTheRomanizationOfTheStationsCountry() {
        assertThat(Romanization.romanize("Београд центар", "RS")).isEqualTo("Beograd centar");
        assertThat(Romanization.romanize("Ниш", "RS")).isEqualTo("Niš");
        assertThat(Romanization.romanize("Пловдив Централна", "BG")).isEqualTo("Plovdiv Tsentralna");
        assertThat(Romanization.romanize("Скопје", "MK")).isEqualTo("Skopje");
        assertThat(Romanization.romanize("Ѓевгелија", "MK")).isEqualTo("Gjevgelija");
        assertThat(Romanization.romanize("Київ-Пасажирський", "UA")).isEqualTo("Kyiv-Pasazhyrskyi");
        assertThat(Romanization.romanize("Ясіня", "UA")).isEqualTo("Yasinia");
    }

    @Test
    void bulgarianEndsAWordInIyaWithIa() {
        assertThat(Romanization.romanize("София", "BG")).isEqualTo("Sofia");
        assertThat(Romanization.romanize("СОФИЯ", "BG")).isEqualTo("SOFIA");
        assertThat(Romanization.romanize("Ямбол", "BG")).isEqualTo("Yambol");
    }

    @Test
    void cyrillicOfAnotherOrUnknownCountryGetsTheDefaultTable() {
        assertThat(Romanization.romanize("Београд центар", null)).isEqualTo("Beograd tsentar");
        assertThat(Romanization.romanize("Щ", "XX")).isEqualTo("Sht");
    }

    @Test
    void greekFollowsElot743WithoutAccents() {
        assertThat(Romanization.romanize("Θεσσαλονίκη", "GR")).isEqualTo("Thessaloniki");
        assertThat(Romanization.romanize("Πειραιάς", "GR")).isEqualTo("Peiraias");
        assertThat(Romanization.romanize("Μπράλος", "GR")).isEqualTo("Bralos");
        assertThat(Romanization.romanize("Λεύκτρα Ευαγγελίστρια", null)).isEqualTo("Lefktra Evangelistria");
        assertThat(Romanization.romanize("ΑΘΗΝΑ", "GR")).isEqualTo("ATHINA");
    }

    @Test
    void textWithALatinLetterOrInAnotherScriptStaysAsItIs() {
        assertThat(Romanization.romanize("Wien Hbf", "AT")).isEqualTo("Wien Hbf");
        assertThat(Romanization.romanize("Belgrad центар", "RS")).isEqualTo("Belgrad центар");
        assertThat(Romanization.romanize("北京南", "CN")).isEqualTo("北京南");
    }

    @Test
    void foldedNamesUseTheDefaultTableAsTheNameMatcherDid() {
        assertThat(Romanization.romanizeFolded("пловдив")).isEqualTo("plovdiv");
        assertThat(Romanization.romanizeFolded("београд")).isEqualTo("beograd");
    }
}
