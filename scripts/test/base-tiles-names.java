import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** The German names of the base map (#572): PlaceNames on places as OpenStreetMap has them, run by base-tiles-test.sh. */
final class BaseTilesNames {

    public static void main(String[] args) throws Exception {
        Path file = Files.createTempFile("station-names", ".json");
        Files.writeString(file, """
                {"languages": ["de", "en"], "places": [
                  {"name": "Milano", "latitude": 45.46, "longitude": 9.19, "city": true,
                   "names": {"de": "Mailand", "en": "Milan"}},
                  {"name": "Sevilla", "latitude": 37.39, "longitude": -5.99, "city": true, "names": {"en": "Seville"}}
                ], "stations": []}""");
        PlaceNames names = new PlaceNames(file);
        Files.delete(file);

        check("only the languages beside English", names.languages().toString(), "[de]");
        check("Wikipedia's title", german(names, 45.46, 9.19, "name", "Milano", "name:de", "Mayland"), "Mailand");
        check("a namesake elsewhere", german(names, 4.9, -74.1, "name", "Milano"), "Milano");
        check("the local name, not the English one", german(names, 37.39, -5.99, "name", "Sevilla", "name:en", "Seville"),
                "Sevilla");
        check("no historical name", german(names, 46.55, 15.64, "name", "Maribor", "name:de", "Marburg an der Drau",
                "name:en", "Maribor"), "Maribor");
        check("the name both languages use", german(names, 45.4, 11.87, "name", "Padova", "name:de", "Padua",
                "name:en", "Padua"), "Padua");
        check("one of two names", german(names, 50.85, 4.35, "name", "Bruxelles - Brussel", "name:de", "Brüssel",
                "name:en", "Brussels"), "Brüssel");
        check("one of two names with a slash", german(names, 39.2, 9.1, "name", "Casteddu/Cagliari", "name:de",
                "Cagliari"), "Cagliari");
        check("no Latin name at home", german(names, 35.68, 139.76, "name", "東京都", "name:de", "Tokio"), "Tokio");
        check("no Latin name at all", german(names, 35.68, 139.76, "name", "東京都"), null);
        check("no name", german(names, 0, 0), null);
        check("a country", PlaceNames.country("AT", "de"), "Österreich");
    }

    private static String german(PlaceNames names, double latitude, double longitude, String... tags) {
        Map<String, Object> byKey = new HashMap<>();
        for (int i = 0; i < tags.length; i += 2) byKey.put(tags[i], tags[i + 1]);
        return names.place(byKey, latitude, longitude, "de").orElse(null);
    }

    private static void check(String what, String actual, String expected) {
        if (!Objects.equals(actual, expected)) {
            throw new AssertionError(what + ": " + actual + " instead of " + expected);
        }
    }
}
