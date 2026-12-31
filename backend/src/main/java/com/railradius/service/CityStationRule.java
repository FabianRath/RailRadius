package com.railradius.service;

import com.railradius.model.Station;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;
import java.util.regex.Pattern;

/**
 * Which stations a search from a whole city starts at (#423), for a city that is not listed by hand. Of the stations
 * that belong to the city, first the main one, then each time the one whose trains reach most stations that those of
 * the chosen ones don't, without a change, for as long as it is worth it. So a stop that all the city's local trains
 * pass is left out, and the terminal of a line of its own is in.
 */
final class CityStationRule {

    // One stop more or less is no reason to start there too
    private static final int MIN_NEW_STATIONS = 3;
    private static final double MIN_NEW_SHARE = 0.02;
    // How far from its centre a city of 250,000 people has stations, and one of five million or more; in between by the
    // population's logarithm
    private static final double SMALL_CITY_METERS = 5_000, LARGE_CITY_METERS = 20_000;
    private static final double SMALL_CITY_PEOPLE = CityListBuild.MIN_PEOPLE, LARGE_CITY_PEOPLE = 5_000_000;
    // A station with the city's name in front may lie farther out, as China's for high-speed trains do
    private static final double NAMED_AFTER_IT_METERS = 25_000;
    // Its 3×3 cells hold every station as far as that up to 60° north
    private static final double CELL_SIZE_DEG = 0.5;
    private static final Pattern AIRPORT = Pattern.compile("airport|flughafen|a[eé]roport|aeropuerto|letisko"
            + "|leti[sš]t[eě]|lotnisko|rep[uü]l[oő]t[eé]r|havaliman|havaalan|luchthaven|lufthavn|flygplats|lentoasema"
            + "|oro uostas|lidosta|空港|机场|jichang|공항|\\bterminal \\d", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private final TimetableStore store;
    private final PointGrid<Station> stations;
    private final PointGrid<OsmCity> places;
    private final Map<Integer, BitSet> reachByStation = new HashMap<>();

    CityStationRule(Collection<Station> stations, TimetableStore store, Collection<OsmCity> places) {
        this.store = store;
        List<Station> served = stations.stream().filter(station -> station.hasCoordinates() && trips(station) > 0
                && !AIRPORT.matcher(station.getName()).find()).toList();
        this.stations = new PointGrid<>(served, CELL_SIZE_DEG, Station::getLatitude, Station::getLongitude);
        this.places = new PointGrid<>(places, CELL_SIZE_DEG, OsmCity::latitude, OsmCity::longitude);
    }

    /**
     * The stations that belong to the city: named after it, or nearer to it than to any other city or town and not
     * named after another large city.
     */
    List<Station> stationsOf(OsmCity city) {
        return stations.near(city.latitude(), city.longitude()).stream().filter(station -> {
            double meters = metersBetween(city, station);
            return meters <= NAMED_AFTER_IT_METERS && isNamedAfter(station, city)
                    || meters <= radiusMeters(city) && nearestPlace(station).equals(city) && !isAnothers(station, city);
        }).toList();
    }

    private boolean isAnothers(Station station, OsmCity city) {
        return places.near(station.getLatitude(), station.getLongitude()).stream()
                .anyMatch(place -> place.population() >= CityListBuild.MIN_PEOPLE && !place.equals(city)
                        && isNamedAfter(station, place));
    }

    private static boolean isNamedAfter(Station station, OsmCity city) {
        String name = comparable(station.getName());
        return city.names().stream().map(CityStationRule::comparable).filter(name::startsWith)
                // Chinese names are written in one word: Hengyangdong is Hengyang's east station
                .anyMatch(one -> "CN".equals(station.getCountry()) || one.length() == name.length()
                        || !Character.isLetter(name.charAt(one.length())));
    }

    /** The name of a station or city as the rule compares them: Xi'an's north station is Xianbei. */
    static String comparable(String name) {
        return StationWords.withoutApostrophes(StationNameVariants.fold(name));
    }

    private OsmCity nearestPlace(Station station) {
        return places.near(station.getLatitude(), station.getLongitude()).stream()
                .min(Comparator.comparingDouble(place -> metersBetween(place, station))).orElseThrow();
    }

    private static double metersBetween(OsmCity city, Station station) {
        return city.metersTo(station.getLatitude(), station.getLongitude());
    }

    private static double radiusMeters(OsmCity city) {
        double size = Math.log(city.population() / SMALL_CITY_PEOPLE) / Math.log(LARGE_CITY_PEOPLE / SMALL_CITY_PEOPLE);
        return SMALL_CITY_METERS + Math.clamp(size, 0, 1) * (LARGE_CITY_METERS - SMALL_CITY_METERS);
    }

    /** Finds where the trains of the stations go without a change, which {@link #choose} needs. */
    void readReach(Collection<Station> wanted) {
        wanted.forEach(station -> reachByStation.putIfAbsent(index(station), new BitSet()));
        BitSet later = new BitSet();
        for (int trip = 0; trip < store.tripCount(); trip++) {
            if (!store.ridesIn(NetworkMode.LIVE, trip)) continue;
            later.clear();
            for (int event = store.endEvent(trip) - 1; event >= store.firstEvent(trip); event--) {
                BitSet reach = reachByStation.get(store.station(event));
                if (reach != null && store.access().mayBoard(event)) reach.or(later);
                if (store.access().mayAlight(event)) later.set(store.station(event));
            }
        }
    }

    /**
     * The stations to start at, the main one first: the one with most stations reached times most trains.
     *
     * @param belonging the city's stations, none of which counts as reached
     * @param free      those of them that no other city has
     */
    List<Station> choose(List<Station> belonging, Collection<Station> free) {
        Map<Station, BitSet> open = new HashMap<>();
        for (Station station : free) {
            BitSet reach = (BitSet) reachByStation.get(index(station)).clone();
            belonging.forEach(own -> reach.clear(index(own)));
            open.put(station, reach);
        }
        List<Station> chosen = new ArrayList<>();
        BitSet reached = new BitSet();
        Station next = best(open, station -> (long) open.get(station).cardinality() * trips(station));
        while (next != null) {
            chosen.add(next);
            reached.or(open.remove(next));
            open.values().forEach(reach -> reach.andNot(reached));
            next = best(open, station -> open.get(station).cardinality());
            if (next != null && !isWorthIt(open.get(next).cardinality(), reached.cardinality())) next = null;
        }
        return chosen;
    }

    private static boolean isWorthIt(int newStations, int reachedStations) {
        return newStations >= MIN_NEW_STATIONS && newStations >= MIN_NEW_SHARE * reachedStations;
    }

    // Among equals the one with more trains, then by ID, so that a rebuild from the same data gives the same list
    private Station best(Map<Station, BitSet> open, ToLongFunction<Station> value) {
        return open.keySet().stream().max(Comparator.comparingLong(value).thenComparingInt(this::trips)
                .thenComparing(Station::getId)).orElse(null);
    }

    private int trips(Station station) {
        return store.stations().indexOf(station.getId()).stream()
                .map(index -> store.stoppingTripCount(index, NetworkMode.LIVE)).findFirst().orElse(0);
    }

    private int index(Station station) {
        return store.stations().indexOf(station.getId()).orElseThrow();
    }
}
