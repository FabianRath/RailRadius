package com.railradius.service;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.field;

/**
 * The translated stop names of one feed's {@code translations.txt}. A translation names its stop by ID
 * ({@code record_id}) or by the untranslated name ({@code field_value}, or {@code trans_id} in the pre-2019 format,
 * which has no {@code table_name} and translates any field by its text). The English ones also name the station
 * where the feed's own name is in another script (#202), as the map draws Latin labels only.
 */
record StopNameTranslations(Map<String, Set<String>> byStopId, Map<String, Set<String>> byName,
                            Map<String, String> englishByStopId, Map<String, String> englishByName) {

    private static final String STOPS_TABLE = "stops";
    private static final String STOP_NAME_FIELD = "stop_name";
    private static final String ENGLISH = "en";
    private static final Pattern LATIN_LETTER = Pattern.compile("\\p{IsLatin}");

    static StopNameTranslations load(ZipFile zipFile) throws IOException {
        StopNameTranslations translations = new StopNameTranslations(
                new HashMap<>(), new HashMap<>(), new HashMap<>(), new HashMap<>());
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "translations.txt")) {
            int tableCol = csv.column("table_name");
            int fieldCol = csv.column("field_name");
            int recordCol = csv.column("record_id");
            int valueCol = csv.column("field_value");
            int legacyIdCol = csv.column("trans_id");
            int languageCol = legacyIdCol >= 0 ? csv.column("lang") : csv.column("language");
            int translationCol = csv.column("translation");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String translation = field(row, translationCol);
                if (translation == null) continue;
                boolean english = isEnglish(field(row, languageCol));
                if (legacyIdCol >= 0) {
                    translations.addByName(field(row, legacyIdCol), translation, english);
                } else if (STOPS_TABLE.equals(field(row, tableCol)) && STOP_NAME_FIELD.equals(field(row, fieldCol))) {
                    String recordId = field(row, recordCol);
                    if (recordId != null) {
                        add(translations.byStopId, recordId, translation);
                        if (english) translations.englishByStopId.putIfAbsent(recordId, translation);
                    } else {
                        translations.addByName(field(row, valueCol), translation, english);
                    }
                }
            }
        }
        return translations;
    }

    /** Adds an English name the feed gives elsewhere than in translations.txt (#244). */
    void addEnglish(String rawStopId, String english) {
        add(byStopId, rawStopId, english);
        englishByStopId.putIfAbsent(rawStopId, english);
    }

    /** Replaces the stop's translations, which are wrong, by this English name ({@link StationOverrides}). */
    void correctEnglish(String rawStopId, String english) {
        byStopId.put(rawStopId, new HashSet<>(Set.of(english)));
        englishByStopId.put(rawStopId, english);
    }

    /** The stop's translated names, by its raw ID and by its name. */
    Set<String> of(String rawStopId, String stopName) {
        Set<String> names = new HashSet<>(byStopId.getOrDefault(rawStopId, Set.of()));
        if (stopName != null) names.addAll(byName.getOrDefault(stopName, Set.of()));
        return names;
    }

    /** The name the station shows: its English translation if the feed's name has no Latin letter, else that name. */
    String displayName(String rawStopId, String stopName) {
        if (stopName == null || LATIN_LETTER.matcher(stopName).find()) return stopName;
        String english = englishByStopId.getOrDefault(rawStopId, englishByName.get(stopName));
        return english != null ? english : stopName;
    }

    private void addByName(String name, String translation, boolean english) {
        add(byName, name, translation);
        if (english && name != null) englishByName.putIfAbsent(name, translation);
    }

    private static boolean isEnglish(String language) {
        if (language == null) return false;
        String lower = language.toLowerCase(Locale.ROOT);
        return lower.equals(ENGLISH) || lower.startsWith(ENGLISH + "-");
    }

    private static void add(Map<String, Set<String>> translations, String key, String translation) {
        if (key != null) translations.computeIfAbsent(key, k -> new HashSet<>()).add(translation);
    }
}
