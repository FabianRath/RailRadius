package com.railradius.service;

import com.railradius.dto.FoundStations;
import com.railradius.dto.ReachableStation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static com.railradius.service.GtfsTestFixtures.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The stream and the journey for a page that takes stations by their number in the names files (#481). */
class NumberedStreamTest {

    @TempDir
    static Path tempDir;

    static TransitGraph gtfs;
    static MapNamesStore names;
    static ReachabilityService service;

    @BeforeAll
    static void loadAndBuild() throws Exception {
        gtfs = GtfsTestFixtures.load(tempDir, "alpha", "beta");
        names = GtfsTestFixtures.mapNamesStore(tempDir, gtfs);
        names.buildServed();
        service = GtfsTestFixtures.reachabilityService(gtfs, names);
    }

    @Test
    void stationsComePackedAndTheFirstEventSaysWhatTheyAreNumbersOf() {
        List<FoundStations> events = stream(new ReachabilityService.Numbers("", null));

        assertThat(events).isNotEmpty().allSatisfy(event -> {
            assertThat(event.getPacked()).isNotEmpty();
            assertThat(event.getIds()).isNull();
            assertThat(event.getOthers()).isEmpty();
        });
        assertThat(events.getFirst().getTable().getVersion()).isEqualTo(names.currentVersion().orElseThrow());
        assertThat(events).filteredOn(event -> event.getTable() != null).hasSize(1);
    }

    @Test
    void withoutNumbersStationsComeAsBefore() {
        assertThat(stream(null)).isNotEmpty().allSatisfy(event -> {
            assertThat(event.getPacked()).isNull();
            assertThat(event.getTable()).isNull();
            assertThat(event.getOthers()).isNotEmpty();
        });
    }

    @Test
    void aServerWithoutNamesFilesSendsWholeStations() {
        ReachabilityService without = GtfsTestFixtures.reachabilityService(gtfs);

        assertThat(stream(without, new ReachabilityService.Numbers("", null)))
                .allSatisfy(event -> assertThat(event.getPacked()).isNull())
                .anySatisfy(event -> assertThat(event.getOthers()).isNotEmpty());
    }

    @Test
    void knownPlacesThatCannotBeReadCountAsNone() {
        StationNumbering numbering = names.numbering(gtfs.served(),
                StoreRegion.regionOf(gtfs.served(), "alpha:A1")).orElseThrow();

        ReachabilityService.Numbers garbled = new ReachabilityService.Numbers(numbering.version(),
                numbering.region() + ":!!");

        assertThat(garbled.knownIn(numbering).isEmpty()).isTrue();
        assertThat(new ReachabilityService.Numbers("other", numbering.region() + ":AQ").knownIn(numbering).isEmpty())
                .isTrue();
        assertThat(new ReachabilityService.Numbers(numbering.version(), numbering.region() + ":AQ").knownIn(numbering)
                .get(0)).isTrue();
    }

    @Test
    void aJourneyAskedByNumberNamesThePathsStationsByNumber() {
        String version = names.currentVersion().orElseThrow();
        List<String> ids = names.stationIds(version, StoreRegion.regionOf(gtfs.served(), "alpha:A1")).orElseThrow()
                .ids();

        ReachableStation journey = service.journey(VISITOR, request("alpha:A1", 3, 0, 180, null),
                ids.indexOf("alpha:A2"), version).orElseThrow();

        assertThat(journey.getStopId()).isEqualTo("alpha:A2");
        assertThat(journey.getPathNumbers())
                .containsExactlyElementsOf(journey.getPath().stream().map(ids::indexOf).toList());
        assertThat(service.journey(VISITOR, request("alpha:A1", 3, 0, 180, null), "alpha:A2").orElseThrow()
                .getPathNumbers()).isNull();
    }

    @Test
    void aJourneyByANumberOfFilesThatAreGoneSaysSo() {
        assertThatThrownBy(() -> service.journey(VISITOR, request("alpha:A1", 3, 0, 180, null), 0, "0123456789abcdef"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        gone -> assertThat(gone.getStatusCode().value()).isEqualTo(410));
        assertThat(service.journey(VISITOR, request("alpha:A1", 3, 0, 180, null), 1_000_000,
                names.currentVersion().orElseThrow())).isEmpty();
    }

    // A search from a whole city (#423): the numbers are those of the city's region, and its stations are all numbered
    @Test
    void aSearchFromACityIsAnsweredByNumberToo(@TempDir Path dir) throws Exception {
        TransitGraph city = GtfsTestFixtures.load(dir, "cityham");
        MapNamesStore cityNames = GtfsTestFixtures.mapNamesStore(dir, city);
        cityNames.buildServed();
        ReachabilityService cityService = GtfsTestFixtures.reachabilityService(city, cityNames);
        String version = cityNames.currentVersion().orElseThrow();
        String region = StoreRegion.regionOf(city.served(), "city:cityham");
        List<String> ids = cityNames.stationIds(version, region).orElseThrow().ids();
        List<FoundStations> events = new ArrayList<>();

        cityService.calculateReachabilityStreaming(VISITOR, request("city:cityham", 3, 0, 180, null), null,
                new ReachabilityService.Numbers("", null), collecting(events));
        ReachableStation journey = cityService.journey(VISITOR, request("city:cityham", 3, 0, 180, null),
                ids.indexOf("cityham:D2"), version).orElseThrow();

        assertThat(events).isNotEmpty().allSatisfy(event -> assertThat(event.getPacked()).isNotEmpty());
        assertThat(events.getFirst().getTable().getRegion()).isEqualTo(region);
        assertThat(journey.getPath()).containsExactly("cityham:C2", "cityham:D2");
        assertThat(journey.getPathNumbers()).containsExactly(ids.indexOf("cityham:C2"), ids.indexOf("cityham:D2"));
        assertThat(cityService.journey(VISITOR, request("city:cityham", 3, 0, 180, null),
                ids.indexOf("cityham:C1"), version)).isEmpty();
    }

    private static List<FoundStations> stream(ReachabilityService.Numbers numbers) {
        return stream(service, numbers);
    }

    private static List<FoundStations> stream(ReachabilityService from, ReachabilityService.Numbers numbers) {
        List<FoundStations> events = new ArrayList<>();
        from.calculateReachabilityStreaming(VISITOR, request("alpha:A1", 3, 0, 180, null), null, numbers,
                collecting(events));
        return events;
    }

    /** Puts the stations events sent to it into the list. */
    private static SseEmitter collecting(List<FoundStations> events) {
        return new SseEmitter() {
            @Override
            public void send(SseEventBuilder event) {
                event.build().stream().map(DataWithMediaType::getData)
                        .filter(FoundStations.class::isInstance)
                        .forEach(data -> events.add((FoundStations) data));
            }
        };
    }
}
