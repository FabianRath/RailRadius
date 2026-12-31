package com.railradius.service;

import com.railradius.util.Coordinates;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A city or town of OSM, for the list of cities a search can start from (#423).
 *
 * @param englishName its name:en, else its name
 * @param population  0 if OSM has none
 */
record OsmCity(String name, String englishName, long population, double latitude, double longitude) {

    private static final Set<String> KINDS = Set.of("city", "town");
    // Districts, streets and small towns that belong to a Chinese, Japanese or Korean city, which OSM has as cities and
    // towns of their own: Taitō in Tokyo, Jianghan in Wuhan
    private static final Pattern PART_OF_A_CITY = Pattern.compile("(区|區|구|街道|镇|鎮|乡|鄉)$");
    // "Alacant / Alicante", "Bruxelles - Brussel"
    private static final Pattern BETWEEN_NAMES = Pattern.compile("\\s*[/;]\\s*|\\s+-\\s+|–");
    private static final Pattern DIGIT_GROUPING = Pattern.compile("[\\s,.\u00a0]");
    private static final Pattern DIGITS = Pattern.compile("\\d{1,9}");
    private static final double DEGREES_E7 = 1e7;

    /** The cities and towns of the names copies that scripts/rail-extract.sh writes; one in several of them once. */
    static List<OsmCity> read(List<Path> namesCopies) throws IOException {
        Map<Long, OsmCity> byId = new LinkedHashMap<>();
        for (Path copy : namesCopies) {
            OsmPbfReader.readTaggedNodes(copy, (id, latE7, lonE7, tags) ->
                    of(latE7, lonE7, tags).ifPresent(city -> byId.putIfAbsent(id, city)));
        }
        return List.copyOf(byId.values());
    }

    static Optional<OsmCity> of(int latE7, int lonE7, Map<String, String> tags) {
        String name = tags.get("name");
        if (name == null || !KINDS.contains(tags.getOrDefault("place", "")) || PART_OF_A_CITY.matcher(name).find()) {
            return Optional.empty();
        }
        String digits = DIGIT_GROUPING.matcher(tags.getOrDefault("population", "")).replaceAll("");
        return Optional.of(new OsmCity(name, tags.getOrDefault("name:en", name),
                DIGITS.matcher(digits).matches() ? Long.parseLong(digits) : 0, latE7 / DEGREES_E7,
                lonE7 / DEGREES_E7));
    }

    /** Its local names, one for each of its languages, then the English one. */
    List<String> names() {
        return Stream.concat(BETWEEN_NAMES.splitAsStream(name), Stream.of(englishName))
                .filter(one -> !one.isBlank()).distinct().toList();
    }

    double metersTo(double toLatitude, double toLongitude) {
        return Coordinates.distanceMeters(latitude, longitude, toLatitude, toLongitude);
    }
}
