package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class StoreComparisonTest {

    private static final ServedPlace START = new ServedPlace("a:1", "Hub", 50.0, 10.0);
    private static final ServedPlace TOWN = new ServedPlace("a:2", "Town", 50.5, 10.0);
    private static final ServedPlace VILLAGE = new ServedPlace("b:3", "Village", 51.0, 10.0);

    private final StoreSummary before = store(Map.of("a", 100, "b", 20), START, TOWN, VILLAGE);

    @Test
    void sameStoreHasNoProblem() {
        StoreComparison comparison = StoreComparison.of(before, before, List.of("a", "b"), Map.of());

        assertThat(comparison.problems()).isEmpty();
        assertThat(comparison.lostStations()).isEmpty();
        assertThat(comparison.splits()).isEmpty();
    }

    @Test
    void feedThatDidNotLoadIsAProblem() {
        StoreSummary after = store(Map.of("a", 100), START, TOWN);

        assertThat(StoreComparison.of(before, after, List.of("a", "b"), Map.of()).problems())
                .contains("feed b has 0 trains a day in the store, before 20");
    }

    // A new feed that fails to load has no trains before either
    @Test
    void zipWithoutTrainsInEitherStoreIsListed() {
        StoreComparison comparison = StoreComparison.of(before, before, List.of("a", "b", "c"), Map.of());

        assertThat(comparison.feedChanges()).contains(new StoreComparison.FeedChange("c", 0, 0));
    }

    @Test
    void stationsThatAreGoneAreAProblem() {
        StoreSummary after = store(Map.of("a", 100, "b", 20), START, TOWN);

        assertThat(StoreComparison.of(before, after, List.of("a", "b"), Map.of()).problems())
                .contains("1 of 3 stations are gone");
    }

    @Test
    void stationsThatNoLongerMergeAreListed() {
        StoreSummary after = store(Map.of("a", 100, "b", 20), START, TOWN, VILLAGE,
                new ServedPlace("c:9", "Town station", 50.501, 10.0));

        assertThat(StoreComparison.of(before, after, List.of("a", "b"), Map.of()).splits())
                .containsExactly("Town (a:2 + c:9)");
    }

    @Test
    void startThatReachesFarLessIsAProblem() {
        StoreSummary after = withMinutes(before, Map.of(START.id(), 0));

        assertThat(StoreComparison.of(before, after, List.of("a", "b"), Map.of()).problems())
                .containsExactly("from Hub only 1 stations are reached, before 3");
    }

    @Test
    void slowerJourneyIsShownAndManyOfThemAreAProblem() {
        StoreSummary after = withMinutes(before, Map.of(START.id(), 0, TOWN.id(), 200, VILLAGE.id(), 200));

        StoreComparison comparison = StoreComparison.of(before, after, List.of("a", "b"), Map.of());

        assertThat(comparison.problems()).containsExactly("from Hub 67% of the stations take over an hour longer");
        assertThat(comparison.slower()).extracting(StoreComparison.JourneyChange::text).singleElement().asString()
                .endsWith(": 1h 0m, now 3h 20m");
    }

    @Test
    void renamedStartIsFoundByItsNewId() {
        ServedPlace renamed = new ServedPlace("a:new1", "Hub", 50.0, 10.0);
        StoreSummary after = store(Map.of("a", 100, "b", 20), renamed, TOWN, VILLAGE);
        Map<String, String> moved = MovedStations.between(before, after, Map.of(), Map.of());

        assertThat(moved).containsExactly(Map.entry("a:1", "a:new1"));
        assertThat(StoreComparison.of(before, after, List.of("a", "b"), moved).problems()).isEmpty();
    }

    @Test
    void mergedAndEarlierMovedStationsLeadToTheStationServedNow() {
        StoreSummary after = store(Map.of("a", 100), START, TOWN);

        Map<String, String> moved = MovedStations.between(before, after, Map.of(VILLAGE.id(), TOWN.id()),
                Map.of("old:3", VILLAGE.id(), "old:4", "gone:4", START.id(), TOWN.id()));

        assertThat(moved).containsOnly(Map.entry(VILLAGE.id(), TOWN.id()), Map.entry("old:3", TOWN.id()));
    }

    @Test
    void closedStationHasNoNewId() {
        assertThat(MovedStations.between(before, store(Map.of("a", 100), START, TOWN), Map.of(), Map.of())).isEmpty();
    }

    @Test
    void startWhoseTrainsHadRunOutBeforeIsNotCompared() {
        StoreSummary expired = new StoreSummary(Map.of(TOWN.id(), TOWN), Map.of(TOWN.id(), 10), Map.of("a", 100),
                Map.of(START.id(), Map.of()));

        assertThat(StoreComparison.of(expired, before, List.of("a", "b"), Map.of()).starts()).isEmpty();
    }

    private static StoreSummary store(Map<String, Integer> trainsByFeed, ServedPlace... stations) {
        Map<String, ServedPlace> byId = Stream.of(stations).collect(Collectors.toMap(ServedPlace::id, place -> place));
        Map<String, Integer> trains = new HashMap<>();
        Map<String, Integer> minutes = new HashMap<>();
        byId.keySet().forEach(id -> {
            trains.put(id, 10);
            minutes.put(id, 60);
        });
        return new StoreSummary(byId, trains, trainsByFeed, Map.of(stations[0].id(), minutes));
    }

    private static StoreSummary withMinutes(StoreSummary store, Map<String, Integer> minutes) {
        return new StoreSummary(store.stations(), store.trainsAtStation(), store.trainsByFeed(),
                Map.of(START.id(), minutes));
    }

    @Test
    void journeysThatAllGotFasterAreNotListedAsSlower() {
        StoreSummary slow = withMinutes(before, Map.of(START.id(), 0, TOWN.id(), 200, VILLAGE.id(), 210));
        StoreSummary fast = withMinutes(before, Map.of(TOWN.id(), 60, VILLAGE.id(), 60));

        StoreComparison comparison = StoreComparison.of(slow, fast, List.of("a", "b"), Map.of());

        assertThat(comparison.slower()).isEmpty();
        assertThat(comparison.faster()).hasSize(1);
    }
}
