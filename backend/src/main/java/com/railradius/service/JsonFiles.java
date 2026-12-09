package com.railradius.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectWriter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** JSON files the build tools write, such as the station name sources (#205). */
final class JsonFiles {

    private static final String PART_SUFFIX = ".part";

    private JsonFiles() {
    }

    /** Written next to the file and moved over it, so an interrupted write keeps the old one. */
    static void write(ObjectWriter writer, Object value, Path file) throws IOException {
        Path part = file.resolveSibling(file.getFileName() + PART_SUFFIX);
        try {
            writer.writeValue(part.toFile(), value);
        } catch (JacksonException e) {
            throw new IOException("Could not write " + part, e);
        }
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
