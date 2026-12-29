package com.railradius.service;

import com.railradius.model.Station;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Substring search over station names, their translations from the feeds and the variants of both
 * ({@link StationNameVariants}). A trigram index finds the candidates, so a search does not scan every station. The
 * index is part of the {@link ServedGraph}: a load builds it ({@link #build}) along with the graph it indexes.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class StationSearchIndex {

    public static final int MAX_LIMIT = 50;
    // The longest stop name in the full data has 78 characters, so only made-up queries are turned away
    public static final int MAX_QUERY_LENGTH = 100;
    private static final int GRAM_LENGTH = 3;
    // Folded queries contain no newline, so a match never spans two variants.
    private static final String VARIANT_SEPARATOR = "\n";
    private static final StationNameVariants NAME_VARIANTS = new StationNameVariants();

    private final TransitGraph graph;

    /**
     * Searchable stations best connected first, their joined name variants at the same positions, and per trigram
     * the ascending positions of the names that contain it. Ascending positions keep candidates in rank order. The
     * first liveCount stations have a live train; after them come those only an expired feed's trains leave, which
     * only the modes that ride those trains search (#280), up to timedCount; and last those only lines without
     * timetable serve, which only the network reach searches (#297).
     */
    record Index(List<Station> ranked, List<String> names, Map<String, int[]> positionsByGram, int liveCount,
                 int timedCount) {
        static final Index EMPTY = new Index(List.of(), List.of(), Map.of(), 0, 0);
    }

    private record RankedStation(Station station, int nextStationCount) {}

    /** The index of these stations, by the variants of their names and translated names. */
    static Index build(Collection<Station> stations, Map<String, Set<String>> translatedNames, LineNetwork lines) {
        TimetableStore store = lines.store();
        Map<Boolean, List<Station>> byLive = stations.stream()
                .filter(s -> s.getName() != null)
                .collect(Collectors.partitioningBy(s -> store.nextStationCount(s.getId()) > 0));
        List<Station> live = bestConnectedFirst(byLive.get(true), s -> store.nextStationCount(s.getId()));
        List<Station> expiredOnly = bestConnectedFirst(byLive.get(false), s -> store.stations().indexOf(s.getId())
                .stream().map(store::theoreticalNextStationCount).findFirst().orElse(0));
        List<Station> ranked = Stream.of(live, expiredOnly, lines.addedStations()).flatMap(List::stream).toList();
        // Folding and romanizing every name is most of the index's work
        List<String> names =
                ranked.parallelStream().map(station -> joinedVariants(station, translatedNames)).toList();

        Map<String, IntList> positions = new HashMap<>();
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            for (int start = 0; start + GRAM_LENGTH <= name.length(); start++) {
                IntList found = positions.computeIfAbsent(name.substring(start, start + GRAM_LENGTH),
                        k -> new IntList());
                // Positions only rise, so a name's repeated trigram is the last one added
                if (found.size() == 0 || found.get(found.size() - 1) != i) found.add(i);
            }
        }
        Map<String, int[]> positionsByGram = new HashMap<>(positions.size() * 2);
        positions.forEach((gram, list) -> positionsByGram.put(gram, list.toArray()));

        log.info("Station search index built: {} stations ({} only in the theoretical network, {} only on "
                        + "lines without timetable), {} trigrams", ranked.size(), expiredOnly.size(),
                lines.addedStations().size(), positionsByGram.size());
        return new Index(ranked, names, positionsByGram, live.size(), live.size() + expiredOnly.size());
    }

    /** The stations with a next station, most next stations first. */
    private static List<Station> bestConnectedFirst(List<Station> stations, ToIntFunction<Station> nextStationCount) {
        return stations.stream()
                .map(station -> new RankedStation(station, nextStationCount.applyAsInt(station)))
                .filter(ranked -> ranked.nextStationCount() > 0)
                .sorted(Comparator.comparingInt(RankedStation::nextStationCount).reversed()
                        .thenComparing(ranked -> ranked.station().getId()))
                .map(RankedStation::station)
                .toList();
    }


    /**
     * The variants of the station's name, of its romanization (#205: the name the page shows for one without Latin
     * letters) and of its translated names, without repeats.
     */
    private static String joinedVariants(Station station, Map<String, Set<String>> translatedNames) {
        // A name with a Latin letter is its own romanization: its variants are only worked out once
        Set<String> names = new LinkedHashSet<>();
        names.add(station.getName());
        names.add(Romanization.romanize(station.getName(), station.getCountry()));
        names.addAll(translatedNames.getOrDefault(station.getId(), Set.of()));
        Set<String> variants = new LinkedHashSet<>();
        names.forEach(name -> variants.addAll(NAME_VARIANTS.variants(name)));
        return withoutHyphens(String.join(VARIANT_SEPARATOR, variants));
    }

    /**
     * Stations with a name variant that contains the query and a train the mode rides, best connected first: in the
     * live mode only stations with a live train, in the others also those of expired feeds (#280), in the network
     * reach also those only lines without timetable serve (#297).
     * @throws SearchRefusal if the limit is outside 1–{@value #MAX_LIMIT} or the query is too long (B44)
     */
    public List<Station> search(String query, int limit, NetworkMode mode) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw SearchRefusal.invalid("The limit must be between 1 and " + MAX_LIMIT);
        }
        if (query.length() > MAX_QUERY_LENGTH) {
            throw SearchRefusal.invalid("The query must be at most " + MAX_QUERY_LENGTH + " characters");
        }
        Index current = graph.served().searchIndex();
        String q = withoutHyphens(StationNameVariants.fold(query));
        int searchable = switch (mode) {
            case LIVE -> current.liveCount();
            case THEORETICAL -> current.timedCount();
            case NETWORK -> current.ranked().size();
        };
        return candidates(current, q)
                .filter(position -> position < searchable && current.names().get(position).contains(q))
                .limit(limit)
                .mapToObj(current.ranked()::get)
                .toList();
    }

    /** "München-Pasing" and "München Pasing" are one name to who searches it. */
    private static String withoutHyphens(String folded) {
        return folded.replace('-', ' ');
    }

    /** Every name containing the query contains each of its trigrams, so the rarest trigram's list suffices. */
    private static IntStream candidates(Index index, String query) {
        if (query.length() < GRAM_LENGTH) return IntStream.range(0, index.ranked().size());
        int[] rarest = null;
        for (int start = 0; start + GRAM_LENGTH <= query.length(); start++) {
            int[] positions = index.positionsByGram().get(query.substring(start, start + GRAM_LENGTH));
            if (positions == null) return IntStream.empty();
            if (rarest == null || positions.length < rarest.length) rarest = positions;
        }
        return IntStream.of(rarest);
    }
}
