package com.railradius.service;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * The rail lines without timetable with their stops (#297), written by {@link UntimedLinesExtract} and read by the
 * server at start ({@link UntimedLines}). A file of its own, not part of the store: the extract takes the store's
 * stations for the served ones, so a store holding these stops would cover their lines at the next build.
 *
 * @param stops the stops of the lines, each once
 */
record UntimedLineData(List<Stop> stops, List<Line> lines) {

    static final UntimedLineData EMPTY = new UntimedLineData(List.of(), List.of());

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /** An OSM stop; a line has a stop of its own for each direction or platform. */
    record Stop(long osmId, String name, double latitude, double longitude) {
    }

    /**
     * An OSM train route.
     *
     * @param name  its number ("S7"), else its name; null without either
     * @param from  the terminus it starts at, null if not mapped
     * @param to    the terminus it runs to, null if not mapped
     * @param stops positions in {@link UntimedLineData#stops}, in riding order
     */
    record Line(String name, String operator, String from, String to, List<Integer> stops) {
    }

    static UntimedLineData read(Path file) throws IOException {
        return JsonFiles.read(JSON, file, UntimedLineData.class);
    }

    void write(Path file) throws IOException {
        JsonFiles.write(JSON.writer(), this, file);
    }
}
