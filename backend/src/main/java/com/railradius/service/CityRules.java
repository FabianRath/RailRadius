package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The cities a search can start from as a whole (#423), from {@code cities.txt}, in its order. */
record CityRules(List<ListedCity> cities) {

    private static final String RESOURCE = "/cities.txt";
    private static final String CITY = "city";
    private static final String STATION = "station";

    /** A city, whose ID is no station's, and the IDs of its stations as listed, the main one first. */
    record ListedCity(String id, String name, List<String> stationIds) {}

    CityRules() {
        this(parse(ResourceLines.read(RESOURCE), RESOURCE));
    }

    /** From a file of the same format, for the tool that writes the list ({@link CityListBuild}). */
    static CityRules read(Path file) {
        return new CityRules(parse(ResourceLines.read(file), file.toString()));
    }

    /**
     * The listed stations that the graph serves no more, also not under a new ID, each with its city (#423).
     *
     * @param moved old station ID -> new one ({@link MovedStations})
     */
    List<String> stationsNotServed(TransitGraph graph, Map<String, String> moved) {
        return cities.stream().flatMap(city -> city.stationIds().stream()
                .filter(id -> graph.getStation(moved.getOrDefault(id, id)) == null)
                .map(id -> city.name() + ": " + id)).toList();
    }

    // Format: city;ID;name, then a line station;ID;name for the reader for each of its stations
    private static List<ListedCity> parse(List<String> lines, String from) {
        List<ListedCity> cities = new ArrayList<>();
        for (String line : lines) {
            List<String> fields = ResourceLines.fields(line);
            if (fields.size() != 3) throw new IllegalStateException("Not three fields in " + from + ": " + line);
            switch (fields.getFirst()) {
                case CITY -> cities.add(new ListedCity(City.ID_PREFIX + fields.get(1), fields.get(2),
                        new ArrayList<>()));
                case STATION -> cities.getLast().stationIds().add(fields.get(1));
                default -> throw new IllegalStateException("Neither a city nor a station in " + from + ": " + line);
            }
        }
        if (cities.stream().map(ListedCity::id).distinct().count() < cities.size()) {
            throw new IllegalStateException("A city is listed twice in " + from);
        }
        return cities;
    }
}
