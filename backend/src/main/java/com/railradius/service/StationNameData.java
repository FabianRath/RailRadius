package com.railradius.service;

import com.railradius.util.ContentVersion;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * What station names in the interface languages are made from (#205), written by {@link StationNameSources} and read
 * by the server at start ({@link StationNameLocalizer}): small, as it holds only names that differ from the local one.
 *
 * @param languages the interface languages it was built for
 * @param places    cities and towns whose Wikipedia title in a language differs from their local name
 * @param stations  OSM stations whose name has no Latin letter and can't be romanized, with their Latin names by
 *                  language
 */
record StationNameData(List<String> languages, List<Place> places, List<OsmStation> stations) {

    static final StationNameData EMPTY = new StationNameData(List.of(), List.of(), List.of());

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /**
     * @param city  a city, else a town: how far from it a station may lie and still be named after it
     * @param names by language ("en" -> "Vienna" for Wien)
     */
    record Place(String name, double latitude, double longitude, boolean city, Map<String, String> names) {
    }

    /** @param names by language, each with a Latin letter */
    record OsmStation(double latitude, double longitude, Map<String, String> names) {
    }

    static StationNameData read(Path file) throws IOException {
        try {
            return JSON.readValue(file.toFile(), StationNameData.class);
        } catch (JacksonException e) {
            throw new IOException("Could not read the station name data " + file, e);
        }
    }

    void write(Path file) throws IOException {
        JsonFiles.write(JSON.writer(), this, file);
    }

    /** The SHA-256 of the file, which its {@link BuildInfo} names it by, as the JSON has no header to hold one. */
    static byte[] contentHash(Path file) throws IOException {
        return ContentVersion.digest().digest(Files.readAllBytes(file));
    }
}
