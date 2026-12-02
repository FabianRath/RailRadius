package com.railradius.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.Period;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The titles of places' Wikipedia articles per language, by Wikidata ID (#205): a place's name in a language as that
 * language's Wikipedia names it ("Mailand" for Milano in German). Kept in a JSON file across builds, so a rebuild only
 * asks Wikidata for places it has not seen and for entries older than {@link #REFRESH_AFTER}: titles rarely change,
 * and the first fetch for the world is a one-off.
 */
final class WikipediaTitles {

    static final Period REFRESH_AFTER = Period.ofDays(180);
    // Sorted, so two builds' files compare line by line
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private static final String PART_SUFFIX = ".part";

    /**
     * @param languages the languages asked for, so one asked for without an article is not asked again
     * @param titles    by language; a language without an article is missing
     */
    record Entry(LocalDate fetchedOn, List<String> languages, Map<String, String> titles) {
    }

    private record CacheFile(Map<String, Entry> entries) {
    }

    // Filled from several fetch threads
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    /** Empty if the file is missing. */
    static WikipediaTitles read(Path file) throws IOException {
        WikipediaTitles titles = new WikipediaTitles();
        if (!Files.isRegularFile(file)) return titles;
        try {
            titles.entries.putAll(JSON.readValue(file.toFile(), CacheFile.class).entries());
        } catch (JacksonException e) {
            throw new IOException("Could not read the Wikipedia titles " + file, e);
        }
        return titles;
    }

    /** Written next to the file and moved over it, so an interrupted write keeps the old one. */
    void write(Path file) throws IOException {
        Path part = file.resolveSibling(file.getFileName() + PART_SUFFIX);
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(part.toFile(), new CacheFile(entries));
        } catch (JacksonException e) {
            throw new IOException("Could not write the Wikipedia titles " + part, e);
        }
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** The IDs to fetch: not known yet, known without one of the languages, or fetched before the refresh age. */
    List<String> due(Collection<String> wikidataIds, List<String> languages, LocalDate today) {
        LocalDate fetchedBefore = today.minus(REFRESH_AFTER);
        return wikidataIds.stream().filter(id -> {
            Entry entry = entries.get(id);
            return entry == null || !entry.languages().containsAll(languages)
                    || entry.fetchedOn().isBefore(fetchedBefore);
        }).sorted().toList();
    }

    void put(String wikidataId, LocalDate fetchedOn, List<String> languages, Map<String, String> titles) {
        entries.put(wikidataId, new Entry(fetchedOn, List.copyOf(languages), Map.copyOf(titles)));
    }

    Optional<String> title(String wikidataId, String language) {
        return Optional.ofNullable(entries.get(wikidataId)).map(entry -> entry.titles().get(language));
    }
}
