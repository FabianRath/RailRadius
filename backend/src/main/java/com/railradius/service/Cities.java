package com.railradius.service;

import com.railradius.model.Station;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The cities of a served graph that a search can start from as a whole (#423), in the order of {@code cities.txt}: the
 * search numbers them on after the stations.
 */
@Slf4j
record Cities(List<City> all, Map<String, City> byId) {

    static final Cities NONE = new Cities(List.of());

    private Cities(List<City> all) {
        this(all, all.stream().collect(Collectors.toUnmodifiableMap(City::id, Function.identity())));
    }

    /**
     * The listed cities of which two stations or more are served.
     *
     * @param stations the stations, by ID, of which those in the store count
     * @param moved the station IDs that feeds have changed since, by the old one ({@link MovedStations})
     */
    static Cities of(CityRules rules, Map<String, Station> stations, TimetableStore store, Map<String, String> moved) {
        List<City> cities = new ArrayList<>();
        for (CityRules.ListedCity listed : rules.cities()) {
            List<Station> found = listed.stationIds().stream()
                    .map(id -> stations.getOrDefault(id, stations.get(moved.get(id))))
                    .filter(station -> station != null && store.stations().indexOf(station.getId()).isPresent())
                    .distinct().toList();
            if (found.isEmpty()) continue;
            Station main = found.getFirst();
            // A region's file, which a browser searches on, holds that region's stations only
            List<Station> ofRegion = found.stream()
                    .filter(station -> StoreRegion.regionOf(station).equals(StoreRegion.regionOf(main))).toList();
            if (ofRegion.size() < listed.stationIds().size()) {
                log.warn("Of the {} stations listed for {}, {} are served", listed.stationIds().size(), listed.name(),
                        ofRegion.size());
            }
            if (ofRegion.size() > 1) cities.add(new City(place(listed, main), ofRegion));
        }
        return new Cities(List.copyOf(cities));
    }

    private static Station place(CityRules.ListedCity listed, Station main) {
        return Station.builder().id(listed.id()).name(listed.name()).latitude(main.getLatitude())
                .longitude(main.getLongitude()).country(main.getCountry()).timeZone(main.getTimeZone())
                .region(main.getRegion()).build();
    }

    Optional<City> find(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    /**
     * The start index of a search from the ID: the store's index of a station, or a city's, numbered on after the
     * stations; empty for an ID that is neither.
     */
    OptionalInt startIndex(String startId, StationTable stations) {
        OptionalInt station = stations.indexOf(startId);
        if (station.isPresent()) return station;
        return IntStream.range(0, all.size()).filter(city -> all.get(city).id().equals(startId))
                .map(city -> stations.size() + city).findFirst();
    }

    /**
     * Each city's stations by their index, all in a row.
     *
     * @param cityStart where each city's start, one more for the end
     */
    record Columns(int[] cityStart, int[] stations) {}

    Columns columns(StationTable stations) {
        IntList cityStart = new IntList();
        IntList cityStations = new IntList();
        cityStart.add(0);
        for (City city : all) {
            for (Station station : city.stations()) {
                cityStations.add(stations.indexOf(station.getId()).orElseThrow());
            }
            cityStart.add(cityStations.size());
        }
        return new Columns(cityStart.toArray(), cityStations.toArray());
    }
}
