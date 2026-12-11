package com.railradius.service;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CountryLocatorTest {

    static CountryLocator countryLocator;

    @BeforeAll
    static void loadBorders() {
        countryLocator = new CountryLocator();
    }

    @Test
    void stationsNearABorderLieInTheirOwnCountry() {
        // Belgian feed's "Aix-la-Chapelle Ouest" and Liège-Guillemins, ~35 km apart across the border
        assertThat(countryLocator.countryAt(50.78078, 6.07055)).contains("DE");
        assertThat(countryLocator.countryAt(50.624551, 5.566698)).contains("BE");
    }

    @Test
    void franceAndNorwayHaveTheirIsoCodes() {
        // Natural Earth's ISO_A2 is "-99" for both; the border file uses ISO_A2_EH
        assertThat(countryLocator.countryAt(48.8443, 2.3744)).contains("FR");
        assertThat(countryLocator.countryAt(59.9111, 10.7528)).contains("NO");
    }

    @Test
    void turkeyIsCoveredOnBothSidesOfTheBosporus() {
        // Edirne station, the Bulgarian feed's last stop in Turkey, and Ankara
        assertThat(countryLocator.countryAt(41.655, 26.581)).contains("TR");
        assertThat(countryLocator.countryAt(39.9364, 32.8436)).contains("TR");
    }

    @Test
    void aCoastalStationIsNearACountryButTheOpenSeaIsNot() {
        // Split station, which the simplified coast puts just into the sea
        assertThat(countryLocator.countryAt(43.50468, 16.44273)).isEmpty();
        assertThat(countryLocator.isNearCountry(43.50468, 16.44273, 5000)).isTrue();
        assertThat(countryLocator.isNearCountry(55.0, 3.0, 5000)).isFalse();
    }

    // #257: the borders hold every country with a station, so the test feed's too
    @Test
    void aPointInAmericaAndOneInEuropeLieInTheirCountries() {
        // New York Penn Station and Vienna main station
        assertThat(countryLocator.countryAt(40.7506, -73.9935)).contains("US");
        assertThat(countryLocator.countryAt(48.1853, 16.3762)).contains("AT");
    }

    @Test
    void theSeaIsInNoCountry() {
        assertThat(countryLocator.countryAt(55.0, 3.0)).isEmpty();
    }
}
