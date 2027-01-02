import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onthegomap.planetiler.util.LanguageUtils;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * What the map calls a city or country in the page's languages other than English (#572). Cities are called as in the
 * station names there (#205), by the places of station-names.json: their names are Wikipedia's titles, as OpenStreetMap
 * has historical ones too ("Marburg" for Maribor). A city without one keeps the name it has at home.
 */
final class PlaceNames {

    private static final String ENGLISH = "en";
    // "Bolzano - Bozen", "Casteddu/Cagliari": both languages of the place, none of them the reader's alone
    private static final Pattern TWO_NAMES = Pattern.compile(" [-–] |/");
    // Both files have the places from OpenStreetMap, but perhaps of different days
    private static final double SAME_PLACE_DEG = 0.1;

    private record Place(double latitude, double longitude, JsonNode names) {}

    private final Map<String, List<Place>> placesByName = new HashMap<>();
    private final List<String> languages = new ArrayList<>();

    /** Reads station-names.json, as scripts/station-names.sh writes it (StationNameData). */
    PlaceNames(Path file) throws IOException {
        JsonNode data = new ObjectMapper().readTree(file.toFile());
        for (JsonNode language : data.get("languages")) {
            if (!language.asText().equals(ENGLISH)) languages.add(language.asText());
        }
        for (JsonNode place : data.get("places")) {
            placesByName.computeIfAbsent(place.get("name").asText(), name -> new ArrayList<>()).add(new Place(
                    place.get("latitude").asDouble(), place.get("longitude").asDouble(), place.get("names")));
        }
    }

    /** The page's languages without English, in which every label is. */
    List<String> languages() {
        return languages;
    }

    /** A country by its code, as the page names it in its texts: both from Unicode's CLDR. */
    static String country(String isoCode, String language) {
        return Locale.of("", isoCode).getDisplayCountry(Locale.of(language));
    }

    /** A place by its OpenStreetMap tags; empty where nothing is better than the English label. */
    Optional<String> place(Map<String, Object> tags, double latitude, double longitude, String language) {
        if (!(tags.get("name") instanceof String local)) return Optional.empty();
        Optional<String> title = placesByName.getOrDefault(local, List.of()).stream()
                .filter(place -> Math.abs(place.latitude() - latitude) < SAME_PLACE_DEG
                        && Math.abs(place.longitude() - longitude) < SAME_PLACE_DEG && place.names().has(language))
                .map(place -> place.names().get(language).asText()).findFirst();
        if (title.isPresent()) return title;
        Object translated = tags.get("name:" + language);
        boolean readsAsOne = LanguageUtils.containsOnlyLatinCharacters(local) && !TWO_NAMES.matcher(local).find();
        // English has no historical German names: what both languages say is in use
        if (readsAsOne && (translated == null || !translated.equals(tags.get("name:" + ENGLISH)))) {
            return Optional.of(local);
        }
        return translated instanceof String name && LanguageUtils.containsOnlyLatinCharacters(name)
                ? Optional.of(name) : Optional.empty();
    }
}
