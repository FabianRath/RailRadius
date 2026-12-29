package com.railradius.service;

import com.railradius.util.PartFiles;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectWriter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.DateTimeException;
import java.util.function.Consumer;

/**
 * JSON files the app keeps between runs (the usage counts, feed alert settings) and the build tools write (station name
 * sources, #205, build infos).
 */
@Slf4j
final class JsonFiles {

    private static final String UNREADABLE_SUFFIX = ".unreadable";

    private JsonFiles() {
    }

    /** Written next to the file and moved over it, so an interrupted write keeps the old one. */
    static void write(ObjectWriter writer, Object value, Path file) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path part = PartFiles.partOf(file);
        try {
            writer.writeValue(part.toFile(), value);
        } catch (JacksonException e) {
            throw new IOException("Could not write " + part, e);
        }
        PartFiles.moveOver(part, file);
    }

    static <T> T read(ObjectMapper json, Path file, Class<T> type) throws IOException {
        try {
            return json.readValue(file.toFile(), type);
        } catch (JacksonException e) {
            throw new IOException("Could not read " + file, e);
        }
    }

    /**
     * Hands each entry of a file holding a JSON array to add; nothing if there is no file. A file that can't be read,
     * or with an entry add rejects with an IllegalArgumentException or a DateTimeException (a date that is none), is
     * moved aside, so the next write can't erase it.
     */
    static <T> void readEach(ObjectMapper json, Path file, Class<T[]> type, Consumer<T> add) {
        if (!Files.exists(file)) return;
        try {
            for (T entry : json.readValue(file.toFile(), type)) add.accept(entry);
        } catch (JacksonException | IllegalArgumentException | DateTimeException e) {
            moveAside(file, e);
        }
    }

    static void moveAside(Path file, Exception reason) {
        Path aside = file.resolveSibling(file.getFileName() + UNREADABLE_SUFFIX);
        log.warn("{} not readable, moving it to {}; starting without it", file, aside, reason);
        try {
            Files.move(file, aside, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("Unreadable {} not moved aside; the next write replaces it", file, e);
        }
    }
}
