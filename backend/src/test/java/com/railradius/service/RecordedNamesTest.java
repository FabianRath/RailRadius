package com.railradius.service;

import com.railradius.dto.StationLabel;
import com.railradius.service.CompactResult.PathSummary;
import com.railradius.model.Station;
import com.railradius.service.ShownStations.Found;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Packs the stations of {@code map-names/recorded.json} to the bytes recorded there, which
 * {@code frontend/test/name-tables.test.js} reads: change both sides of the format or neither.
 */
class RecordedNamesTest {

    private static final JsonMapper JSON = new JsonMapper();

    @Test
    void theFilesAndAnswersArePackedAsRecorded() throws IOException {
        JsonNode recorded = read();
        Map<String, String> shown = new TreeMap<>();
        recorded.get("shown").properties().forEach(name -> shown.put(name.getKey(), name.getValue().asString()));
        String language = recorded.get("language").asString();
        Map<String, Object> packed = new TreeMap<>();

        recorded.get("regions").properties().forEach(region -> {
            RegionNames.Built built = RegionNames.of(labels(region.getValue()), Map.of(language, shown), JSON);
            Map<String, Object> files = new TreeMap<>();
            built.files().forEach((name, content) -> {
                if (name.endsWith(".bin")) files.put(name, Base64.getEncoder().encodeToString(content));
                else files.put(name, JSON.readTree(content));
            });
            StationNumbering numbering = StationNumbering.of("v1", region.getKey(), built);
            NumberedAnswer first = new NumberedAnswer(numbering, true, 1, new BitSet());
            List<String> events = answer(first, built, recorded.get("answers").get(region.getKey()));
            // Again with the places of every block, which the first answer or the files have brought
            BitSet known = new BitSet();
            known.set(0, built.firstNumbers().length - 1);
            List<String> again = answer(new NumberedAnswer(numbering, true, 1, known), built,
                    recorded.get("answers").get(region.getKey()));
            packed.put(region.getKey(), Map.of("bounds", built.bounds(), "files", files, "answer", events,
                    "answerWithKnownPlaces", again));
        });

        assertThat(JSON.readTree(JSON.writeValueAsString(packed))).isEqualTo(recorded.get("packed"));
    }

    private static List<String> answer(NumberedAnswer answer, RegionNames.Built built, JsonNode events) {
        List<String> packed = new ArrayList<>();
        events.forEach(event -> {
            int transfers = event.get("transfers").asInt();
            List<Found> found = StreamSupport.stream(event.get("stations").spliterator(), false)
                    .map(station -> found(built, transfers, station)).toList();
            packed.add(answer.pack(transfers, found));
        });
        return packed;
    }

    private static Found found(RegionNames.Built built, int transfers, JsonNode station) {
        String id = station.get("id").asString();
        assertThat(built.stations()).extracting(StationLabel::getId).contains(id);
        Station served = Station.builder().id(id).build();
        Frequency frequency = new Frequency(station.get("days").asInt(), station.get("departures").asInt(),
                station.get("coveredDays").asInt());
        return new Found(served, new PathSummary(transfers, station.get("minutes").asInt(),
                station.get("estimated").asBoolean(), station.get("untimed").asBoolean(), frequency), true);
    }

    private static List<StationLabel> labels(JsonNode stations) {
        return StreamSupport.stream(stations.spliterator(), false)
                .map(station -> new StationLabel(station.get(0).asString(), station.get(1).asString(),
                        station.get(2).isNull() ? null : station.get(2).asString(), station.get(3).asDouble(),
                        station.get(4).asDouble(), station.get(5).asInt()))
                .toList();
    }

    private JsonNode read() throws IOException {
        try (InputStream in = Objects.requireNonNull(getClass().getResourceAsStream("/map-names/recorded.json"))) {
            return JSON.readTree(in);
        }
    }
}
