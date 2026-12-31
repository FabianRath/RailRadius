package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.service.StationWordIndex.Match;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Search over the words ({@link StationWords}) of station names, their translations from the feeds and the variants of
 * both ({@link StationNameVariants}). The index is part of the {@link ServedGraph}: a load builds it ({@link #build})
 * along with the graph it indexes.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class StationSearchIndex {

    public static final int MAX_LIMIT = 50;
    // The longest stop name in the full data has 78 characters, so only made-up queries are turned away
    public static final int MAX_QUERY_LENGTH = 100;

    // Enough for Wien Hbf before Wiener Neustadt, and still Hamburg before West Ham for "ham" (measured, #399)
    private static final int WHOLE_WORDS_FACTOR = 5;

    private final TransitGraph graph;

    /**
     * Searchable stations best connected first, and the words of their names. The first liveCount stations have a live
     * train; after them come those only an expired feed's trains leave, which only the modes that ride those trains
     * search (#280), up to timedCount; and last those only lines without timetable serve, which only the network reach
     * searches (#297). A city that is a start (#423) stands among them as a station with its stations' next ones.
     * @param nextStations how many next stations each station with a live train has
     */
    record Index(List<Station> ranked, StationWordIndex words, int[] nextStations, int liveCount, int timedCount) {
        static final Index EMPTY = new Index(List.of(), StationWordIndex.EMPTY, new int[0], 0, 0);
    }

    /** What to look for where no station has a word that begins as typed. */
    private record Fallback(List<String> words, Match match) {}

    private record RankedStation(Station station, int nextStationCount) {}

    /** The index of these stations and the cities, by the variants of their names and translated names. */
    static Index build(Collection<Station> stations, Map<String, Set<String>> translatedNames, LineNetwork lines,
                       Cities cities) {
        TimetableStore store = lines.store();
        ToIntFunction<Station> liveNext = ofStart(cities, store::nextStationCount);
        ToIntFunction<Station> theoreticalNext = ofStart(cities, stopId -> store.stations().indexOf(stopId).stream()
                .map(store::theoreticalNextStationCount).findFirst().orElse(0));
        Map<Boolean, List<Station>> byLive = Stream.concat(cities.all().stream().map(City::place), stations.stream())
                .filter(s -> s.getName() != null)
                .collect(Collectors.partitioningBy(s -> liveNext.applyAsInt(s) > 0));
        List<Station> live = bestConnectedFirst(byLive.get(true), liveNext);
        List<Station> expiredOnly = bestConnectedFirst(byLive.get(false), theoreticalNext);
        List<Station> ranked = Stream.of(live, expiredOnly, lines.addedStations()).flatMap(List::stream).toList();
        // Folding and romanizing every name is most of the index's work
        StationWordIndex words = StationWordIndex.of(
                ranked.parallelStream().map(station -> words(station, translatedNames)).toList());

        log.info("Station search index built: {} stations ({} only in the theoretical network, {} only on "
                        + "lines without timetable), {} words", ranked.size(), expiredOnly.size(),
                lines.addedStations().size(), words.words().size());
        int[] nextStations = live.stream().mapToInt(liveNext).toArray();
        return new Index(ranked, words, nextStations, live.size(), live.size() + expiredOnly.size());
    }

    /** A station's count as a start's: a city has its stations' together, so it comes before each of them. */
    private static ToIntFunction<Station> ofStart(Cities cities, ToIntFunction<String> ofStation) {
        return start -> cities.find(start.getId())
                .map(city -> city.stations().stream().map(Station::getId).mapToInt(ofStation).sum())
                .orElseGet(() -> ofStation.applyAsInt(start.getId()));
    }

    /** The stations with a next station, most next stations first, of equal ones a city. */
    private static List<Station> bestConnectedFirst(List<Station> stations, ToIntFunction<Station> nextStationCount) {
        return stations.stream()
                .map(station -> new RankedStation(station, nextStationCount.applyAsInt(station)))
                .filter(ranked -> ranked.nextStationCount() > 0)
                .sorted(Comparator.comparingInt(RankedStation::nextStationCount).reversed()
                        .thenComparing(ranked -> !ranked.station().getId().startsWith(City.ID_PREFIX))
                        .thenComparing(ranked -> ranked.station().getId()))
                .map(RankedStation::station)
                .toList();
    }

    /**
     * The words of the station's name, of its romanization (#205: the name the page shows for one without Latin
     * letters) and of its translated names, in all their variants.
     */
    private static Set<String> words(Station station, Map<String, Set<String>> translatedNames) {
        // A name with a Latin letter is its own romanization: its variants are only worked out once
        Set<String> names = new HashSet<>(translatedNames.getOrDefault(station.getId(), Set.of()));
        names.add(station.getName());
        names.add(Romanization.romanize(station.getName(), station.getCountry()));
        return names.stream().flatMap(name -> StationNameVariants.APP.variants(name).stream()).distinct()
                .flatMap(variant -> StationWords.ofName(variant).stream()).collect(Collectors.toSet());
    }

    /**
     * Stations whose names have every typed word and which a train the mode rides leaves: in the live mode only
     * stations with a live train, in the others also those of expired feeds (#280), in the network reach also those
     * only lines without timetable serve (#297). First those with words that begin as typed, best connected first,
     * where whole words count {@value #WHOLE_WORDS_FACTOR}-fold; then those with the letters inside a word. Where no
     * word begins as typed, words for "station" need not be in the name, and then a word may have one typing error
     * (#399).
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
        int searchable = switch (mode) {
            case LIVE -> current.liveCount();
            case THEORETICAL -> current.timedCount();
            case NETWORK -> current.ranked().size();
        };
        List<String> typed = StationWords.ofQuery(query);
        if (typed.isEmpty()) return List.of();
        BitSet whole = current.words().stationsWith(typed, Match.WHOLE, searchable);
        BitSet begun = current.words().stationsWith(typed, Match.START, searchable);
        Set<Integer> found = begun.stream().boxed().sorted(Comparator.comparingInt((Integer position) ->
                weight(current, position, whole.get(position))).reversed()).limit(limit)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (found.size() < limit) {
            current.words().stationsWith(typed, Match.INSIDE, searchable).stream().forEach(found::add);
        }
        if (begun.isEmpty()) fallback(current, typed, searchable).stream().forEach(found::add);
        return found.stream().limit(limit).map(current.ranked()::get).toList();
    }

    /** None for a station without a live train, so it comes after those with one. */
    private static int weight(Index index, int position, boolean hasWholeWords) {
        if (position >= index.liveCount()) return 0;
        return index.nextStations()[position] * (hasWholeWords ? WHOLE_WORDS_FACTOR : 1);
    }

    /** The stations of the first way to read the typed words that finds any. */
    private static BitSet fallback(Index index, List<String> typed, int searchable) {
        List<String> place = StationWords.namingAPlace(typed);
        return Stream.of(new Fallback(place, Match.WHOLE), new Fallback(place, Match.START),
                        new Fallback(typed, Match.WHOLE_WITH_ERROR), new Fallback(typed, Match.START_WITH_ERROR),
                        new Fallback(place, Match.WHOLE_WITH_ERROR), new Fallback(place, Match.START_WITH_ERROR))
                .distinct()
                .map(way -> index.words().stationsWith(way.words(), way.match(), searchable))
                .filter(stations -> !stations.isEmpty()).findFirst().orElseGet(BitSet::new);
    }
}
