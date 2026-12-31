package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.service.CityRules.ListedCity;
import com.railradius.util.ResourceLines;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Writes {@code cities.txt}, the cities a search can start from as a whole (#423), run by scripts/city-list.sh: those
 * listed by hand, and every other city of OSM with at least {@link #MIN_PEOPLE} people for which
 * {@link CityStationRule} finds two stations or more. A city keeps the ID it had in the list before, as shared links
 * hold it.
 */
@Slf4j
public final class CityListBuild {

    static final int MIN_PEOPLE = 250_000;
    // A city listed by hand is OSM's of that name whose centre is no farther from its main station
    private static final double SAME_CITY_METERS = 30_000;
    private static final Pattern NOT_IN_AN_ID = Pattern.compile("[^a-z0-9]");
    private static final String HEADER = """
            # Cities a search can start from as a whole (#423, CityRules): from all the stations listed here at once.
            # Written by scripts/city-list.sh: don't edit it here, but scripts/city-list/by-hand.txt for a city whose
            # stations are to be chosen by hand, and exceptions.txt beside it.
            # Read at each start: a change here needs a new jar, not a new store. A feed may change a station's ID: the
            # search then finds it by moved-stations.tsv, and the data refresh's report names a station that is gone.
            # Format: city;ID;name as its stations are named, then its stations, the main one first: station;ID;name for
            # the reader.
            """;

    private final Served served;
    private final Map<String, Station> stations;
    // By their ID, which is also the list's order
    private final Map<String, ListedCity> cities = new TreeMap<>();
    // The stations that a city has: none is in two
    private final Set<String> taken = new HashSet<>();

    /**
     * What the list takes from the full store.
     *
     * @param moved old station ID -> new one ({@link MovedStations})
     */
    record Served(Collection<Station> stations, TimetableStore store, Map<String, String> moved) {}

    /**
     * What is chosen by hand.
     *
     * @param cities            cities taken over as they are
     * @param stationsElsewhere the IDs of stations that the rule would give to a city they are not in
     * @param leftOut           the names of OSM's cities that must not be listed
     */
    record Choices(List<ListedCity> cities, Set<String> stationsElsewhere, Set<String> leftOut) {

        static Choices read(Path byHand, Path exceptions) {
            Map<String, Set<String>> named = ResourceLines.read(exceptions).stream().map(ResourceLines::fields)
                    .collect(Collectors.groupingBy(List::getFirst, Collectors.mapping(fields -> fields.get(1),
                            Collectors.toSet())));
            return new Choices(CityRules.read(byHand).cities(), named.getOrDefault("elsewhere", Set.of()),
                    named.getOrDefault("left-out", Set.of()));
        }
    }

    private CityListBuild(Served served) {
        this.served = served;
        stations = served.stations().stream().collect(Collectors.toMap(Station::getId, Function.identity()));
    }

    /**
     * Arguments: the full store, the cities listed by hand, the exceptions to the rule, the list to write, then one or
     * more names copies.
     */
    public static void main(String[] args) throws IOException {
        if (args.length < 5) {
            throw new IllegalArgumentException("Usage: CityListBuild <store> <by-hand.txt> <exceptions.txt> "
                    + "<cities.txt> <extract.names.osm.pbf>...");
        }
        BinaryCacheStore.BinaryCacheData data = new BinaryCacheStore(args[0]).load().orElseThrow();
        Served served = new Served(data.stations(), data.store(), MovedStations.readBeside(Path.of(args[0])));
        List<OsmCity> places = OsmCity.read(Arrays.stream(args, 4, args.length).map(Path::of).toList());
        Path listFile = Path.of(args[3]);
        List<ListedCity> before = CityRules.read(listFile).cities();
        Choices choices = Choices.read(Path.of(args[1]), Path.of(args[2]));
        List<ListedCity> cities = cities(served, places, choices, before);
        Files.writeString(listFile, text(cities, data));
        Set<String> ids = cities.stream().map(ListedCity::id).collect(Collectors.toSet());
        before.stream().filter(city -> !ids.contains(city.id())).forEach(city ->
                log.warn("{} is no longer in the list: links to {} find nothing now", city.name(), city.id()));
        log.info("{} cities with {} stations in {}, {} cities before", cities.size(),
                cities.stream().mapToInt(city -> city.stationIds().size()).sum(), listFile, before.size());
    }

    /** @param before the list as it was, whose IDs the cities keep */
    static List<ListedCity> cities(Served served, List<OsmCity> places, Choices choices, List<ListedCity> before) {
        CityListBuild build = new CityListBuild(served);
        choices.cities().forEach(build::addAsListed);
        build.addByRule(places, choices, before);
        return List.copyOf(build.cities.values());
    }

    private void addAsListed(ListedCity city) {
        List<String> ids = city.stationIds().stream().map(this::idNow).toList();
        ids.stream().filter(id -> !stations.containsKey(id))
                .forEach(id -> log.warn("{}: the store has no station {}", city.name(), id));
        add(new ListedCity(city.id(), city.name(), ids));
    }

    private void addByRule(List<OsmCity> places, Choices choices, List<ListedCity> before) {
        // The largest first: it gets the ID without an addition, and a station that belongs to two
        List<OsmCity> large = places.stream()
                .filter(place -> place.population() >= MIN_PEOPLE)
                .filter(place -> Collections.disjoint(choices.leftOut(), place.names()))
                .filter(place -> cities.values().stream().noneMatch(city -> isSame(place, city)))
                .sorted(Comparator.comparingLong(OsmCity::population).reversed()).toList();
        CityStationRule rule = new CityStationRule(served.stations().stream()
                .filter(station -> !choices.stationsElsewhere().contains(station.getId())).toList(), served.store(),
                places);
        Map<OsmCity, List<Station>> belonging = new LinkedHashMap<>();
        large.forEach(city -> belonging.put(city, rule.stationsOf(city)));
        rule.readReach(belonging.values().stream().flatMap(List::stream).collect(Collectors.toSet()));
        belonging.forEach((city, own) -> {
            List<Station> chosen = rule.choose(own,
                    own.stream().filter(station -> !taken.contains(station.getId())).toList());
            if (chosen.size() < 2) return;
            String name = nameLikeItsStations(city, chosen);
            List<String> ids = chosen.stream().map(Station::getId).toList();
            String id = idBefore(name, ids, before)
                    .orElseGet(() -> newId(name, city, chosen.getFirst().getCountry(), before));
            add(new ListedCity(id, name, ids));
        });
    }

    private void add(ListedCity city) {
        cities.put(city.id(), city);
        taken.addAll(city.stationIds());
    }

    private String idNow(String stationId) {
        return stations.containsKey(stationId) ? stationId : served.moved().getOrDefault(stationId, stationId);
    }

    private boolean isSame(OsmCity place, ListedCity city) {
        Station main = stations.get(city.stationIds().getFirst());
        return main != null && place.metersTo(main.getLatitude(), main.getLongitude()) <= SAME_CITY_METERS
                && place.names().stream().map(StationNameVariants::fold)
                        .anyMatch(StationNameVariants.fold(city.name())::equals);
    }

    /**
     * The city's name as one of its stations has it, so that both are searched and translated alike: "Chengdu", not
     * "成都市", as China's feed writes pinyin; else its local name, or the English one if that has no Latin letter.
     */
    private static String nameLikeItsStations(OsmCity city, List<Station> chosen) {
        List<String> stationNames = chosen.stream().map(station -> CityStationRule.comparable(station.getName()))
                .toList();
        return city.names().stream()
                .filter(name -> stationNames.stream().anyMatch(of -> of.contains(CityStationRule.comparable(name))))
                .findFirst()
                .orElseGet(() -> Romanization.hasLatinLetter(city.name()) ? city.names().getFirst()
                        : city.englishName());
    }

    /** The ID of the city of that name in the list before that has one of the stations. */
    private Optional<String> idBefore(String name, List<String> stationIds, List<ListedCity> before) {
        return before.stream().filter(city -> city.name().equals(name) && !cities.containsKey(city.id())
                        && city.stationIds().stream().map(this::idNow).anyMatch(stationIds::contains))
                .map(ListedCity::id).findFirst();
    }

    /** Its name in Latin letters; if another city has that, with its country, and if that is taken too, a number. */
    private String newId(String name, OsmCity city, String country, List<ListedCity> before) {
        String latin = Romanization.romanize(name, country);
        String word = NOT_IN_AN_ID.matcher(StationNameVariants.fold(
                Romanization.hasLatinLetter(latin) ? latin : city.englishName())).replaceAll("");
        Stream<String> additions = Stream.concat(Stream.ofNullable(country).map(code -> code.toLowerCase(Locale.ROOT)),
                IntStream.iterate(2, number -> number + 1).mapToObj(Integer::toString));
        return Stream.concat(Stream.of(word), additions.map(addition -> word + "-" + addition))
                .map(one -> City.ID_PREFIX + one)
                .filter(id -> !cities.containsKey(id) && before.stream().noneMatch(old -> old.id().equals(id)))
                .findFirst().orElseThrow();
    }

    private static String text(List<ListedCity> cities, BinaryCacheStore.BinaryCacheData data) {
        Map<String, String> names = data.stations().stream()
                .collect(Collectors.toMap(Station::getId, Station::getName));
        names.putAll(data.displayNames());
        StringBuilder text = new StringBuilder(HEADER);
        for (ListedCity city : cities) {
            text.append("\ncity;").append(city.id().substring(City.ID_PREFIX.length())).append(';')
                    .append(city.name()).append('\n');
            // A ; would end the name
            city.stationIds().forEach(id -> text.append("station;").append(id).append(';')
                    .append(names.getOrDefault(id, "not served").replace(';', ',')).append('\n'));
        }
        return text.toString();
    }
}
