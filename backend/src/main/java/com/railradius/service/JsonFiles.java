package com.railradius.service;

import com.railradius.util.ContentVersion;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectWriter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Consumer;

/** JSON files the app keeps between runs (the usage counts) and the build tools write (station name sources, #205). */
@Slf4j
final class JsonFiles {

    private static final String PART_SUFFIX = ".part";
    private static final String UNREADABLE_SUFFIX = ".unreadable";

    private JsonFiles() {
    }

    /** Written next to the file and moved over it, so an interrupted write keeps the old one. */
    static void write(ObjectWriter writer, Object value, Path file) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path part = file.resolveSibling(file.getFileName() + PART_SUFFIX);
        try {
            writer.writeValue(part.toFile(), value);
        } catch (JacksonException e) {
            throw new IOException("Could not write " + part, e);
        }
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static <T> T read(ObjectMapper json, Path file, Class<T> type) throws IOException {
        try {
            return json.readValue(file.toFile(), type);
        } catch (JacksonException e) {
            throw new IOException("Could not read " + file, e);
        }
    }

    /** The SHA-256 of a file, which its {@link BuildInfo} names it by, as JSON has no header to hold one. */
    static byte[] contentHash(Path file) throws IOException {
        return ContentVersion.digest().digest(Files.readAllBytes(file));
    }

    /**
     * Hands each entry of a file holding a JSON array to add; nothing if there is no file. A file that can't be read,
     * or with an entry add rejects with an IllegalArgumentException, is moved aside, so the next write can't erase it.
     */
    static <T> void readEach(ObjectMapper json, Path file, Class<T[]> type, Consumer<T> add) {
        if (!Files.exists(file)) return;
        try {
            for (T entry : json.readValue(file.toFile(), type)) add.accept(entry);
        } catch (JacksonException | IllegalArgumentException e) {
            Path aside = file.resolveSibling(file.getFileName() + UNREADABLE_SUFFIX);
            log.warn("{} not readable, moving it to {}; starting without it", file, aside, e);
            moveAside(file, aside);
        }
    }

    private static void moveAside(Path file, Path aside) {
        try {
            Files.move(file, aside, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("Unreadable {} not moved aside; the next write replaces it", file, e);
        }
    }
}
