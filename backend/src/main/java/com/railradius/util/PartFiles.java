package com.railradius.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Files written next to their place and moved over it when complete, so nobody reads half a file. */
public final class PartFiles {

    public static final String SUFFIX = ".part";

    private PartFiles() {}

    /** Where to write the file before it is complete. */
    public static Path partOf(Path file) {
        return file.resolveSibling(file.getFileName() + SUFFIX);
    }

    /** Puts the complete part in the file's place, replacing what is there. */
    public static void moveOver(Path part, Path file) throws IOException {
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
