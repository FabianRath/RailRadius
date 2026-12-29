package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.ContentVersion;
import com.railradius.util.Coordinates;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Station names in an interface language, with Latin letters wherever a source has them (#205). A name without Latin
 * letters becomes the feed's English name (already the station's name, {@link StopNameTranslations}), else the name
 * romanized by its country's official system ({@link Romanization}), else, for scripts that has none for (Han), the
 * nearest OSM station's name in the language. OSM comes last as its Latin names of Cyrillic and Greek stations follow
 * no one system ("Backa Topola" for Bačka Topola, the Russian-style "Kazatin" for Koziatyn). Then the city or town
 * whose local name is a word run of the name is replaced by its name in the language ("Wien Meidling" → "Vienna
 * Meidling"). Made from {@link StationNameData}, read
 * at start, matched against whatever stations are served, so a feed update needs no rebuild of that file. Without
 * the file, names are only romanized.
 */
@Component
@Slf4j
public class StationNameLocalizer {

    private static final double OSM_STATION_RADIUS_METERS = 300;
    // A city's stations lie farther from its centre node than a town's
    private static final double CITY_RADIUS_METERS = 20_000;
    private static final double TOWN_RADIUS_METERS = 8_000;
    // The 3×3 cells around a station cover the radius up to about 60° north
    private static final double PLACE_CELL_SIZE_DEG = 0.4;
    private static final double OSM_STATION_CELL_SIZE_DEG = 0.01;

    /** A nearby place's local name in Latin letters, its name in the language and how far the station is from it. */
    private record PlaceName(String local, String translated, double meters) {}

    private static final Comparator<PlaceName> LONGEST_THEN_NEAREST = Comparator
            .<PlaceName>comparingInt(place -> -place.local().length()).thenComparingDouble(PlaceName::meters);

    private final StationNameData data;
    private final PointGrid<StationNameData.Place> places;
    private final PointGrid<StationNameData.OsmStation> osmStations;

    @Autowired
    public StationNameLocalizer(@Value("${railradius.station-names.file:data/station-names.json}") String file) {
        this(readOrEmpty(Path.of(file)));
    }

    StationNameLocalizer(StationNameData data) {
        this.data = data;
        places = new PointGrid<>(data.places(), PLACE_CELL_SIZE_DEG, StationNameData.Place::latitude,
                StationNameData.Place::longitude);
        osmStations = new PointGrid<>(data.stations(), OSM_STATION_CELL_SIZE_DEG,
                StationNameData.OsmStation::latitude, StationNameData.OsmStation::longitude);
    }

    /** The languages the name data was built for; empty without it. */
    List<String> languages() {
        return data.languages();
    }

    /** Station ID → its name in the language, for each station whose name there differs from its own. */
    Map<String, String> names(Collection<Station> stations, String language) {
        Map<String, String> names = new HashMap<>();
        for (Station station : stations) {
            String name = localized(station, language);
            if (name != null && !name.equals(station.getName())) names.put(station.getId(), name);
        }
        return names;
    }

    String localized(Station station, String language) {
        String name = station.getName();
        if (name == null || !station.hasCoordinates()) return name;
        String country = station.getCountry();
        String romanized = Romanization.romanize(name, country);
        String latin = Romanization.hasLatinLetter(romanized) ? romanized
                : osmStationName(station, language).orElse(romanized);
        return withPlaceName(latin, station, language, country);
    }

    /** The name in the language of the nearest OSM station within its radius that has one. */
    private Optional<String> osmStationName(Station station, String language) {
        double nearestMeters = OSM_STATION_RADIUS_METERS;
        String nearest = null;
        for (StationNameData.OsmStation osm : osmStations.near(station.getLatitude(), station.getLongitude())) {
            String name = osm.names().get(language);
            double meters = distanceMeters(station, osm.latitude(), osm.longitude());
            if (name != null && meters <= nearestMeters) {
                nearestMeters = meters;
                nearest = name;
            }
        }
        return Optional.ofNullable(nearest);
    }

    /**
     * The name with the nearby place's local name replaced by its name in the language: the longest such name, then
     * the nearest place. Unchanged if the rest of the name has the translated name already ("Sierre/Siders" in
     * German).
     */
    private String withPlaceName(String name, Station station, String language, String country) {
        String lowerName = name.toLowerCase(Locale.ROOT);
        Optional<PlaceName> best = places.near(station.getLatitude(), station.getLongitude()).stream()
                .filter(place -> place.names().get(language) != null
                        && distanceMeters(station, place.latitude(), place.longitude()) <= radiusMeters(place))
                .map(place -> new PlaceName(Romanization.romanize(place.name(), country), place.names().get(language),
                        distanceMeters(station, place.latitude(), place.longitude())))
                .filter(place -> !place.local().equals(place.translated())
                        && lowerName.contains(place.local().toLowerCase(Locale.ROOT))
                        && word(place.local()).matcher(name).find())
                .min(LONGEST_THEN_NEAREST);
        if (best.isEmpty()) return name;
        String translated = best.get().translated();
        Matcher local = word(best.get().local()).matcher(name);
        if (word(translated).matcher(local.replaceAll("")).find()) return name;
        return local.replaceAll(Matcher.quoteReplacement(translated));
    }

    private static double radiusMeters(StationNameData.Place place) {
        return place.city() ? CITY_RADIUS_METERS : TOWN_RADIUS_METERS;
    }

    /** The text as a whole word run, in any case: "Wien" in "Wien Hbf", not in "Wiener Neustadt". */
    static Pattern word(String text) {
        return Pattern.compile(StationNameVariants.wholeWordRegex(text),
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static double distanceMeters(Station station, double latitude, double longitude) {
        return Coordinates.distanceMeters(station.getLatitude(), station.getLongitude(), latitude, longitude);
    }

    private static StationNameData readOrEmpty(Path file) {
        if (!Files.isRegularFile(file)) {
            log.info("No station name data at {}: station names are only romanized; build it with "
                    + "scripts/station-names.sh", file.toAbsolutePath());
            return StationNameData.EMPTY;
        }
        try {
            StationNameData data = StationNameData.read(file);
            BuildInfo.log(file, ContentVersion.sha256(List.of(file)));
            log.info("Station name data: {} places and {} stations in {}", data.places().size(),
                    data.stations().size(), data.languages());
            return data;
        } catch (IOException e) {
            log.warn("Station name data {} unreadable, station names are only romanized", file, e);
            return StationNameData.EMPTY;
        }
    }
}
