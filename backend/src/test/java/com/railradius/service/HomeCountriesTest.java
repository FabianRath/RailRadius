package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

class HomeCountriesTest {

    @Test
    void aFeedIsAtHomeWhereMoreThanHalfOfItsStationsLie() {
        assertThat(HomeCountries.of("austria", List.of("AT", "AT", "DE"))).contains("AT");
        assertThat(HomeCountries.of("eurostar", List.of("FR", "BE", "NL", "FR"))).isEmpty();
    }

    @Test
    void aFeedOfTheRuleFileIsAtHomeThereThoughMostOfItsStationsLieAbroad() {
        List<Station> stations = List.of(station("ukraine:1", "UA"), station("ukraine:2", "HU"),
                station("ukraine:3", "HU"), station("hungary:1", "HU"));

        assertThat(HomeCountries.bySource(stations)).containsOnly(
                entry("ukraine", "UA"),
                entry("hungary", "HU"));
        assertThat(HomeCountries.of("ukraine", List.of("UA", "HU", "HU"))).contains("UA");
    }

    private static Station station(String id, String country) {
        Station station = new Station();
        station.setId(id);
        station.setCountry(country);
        return station;
    }
}
