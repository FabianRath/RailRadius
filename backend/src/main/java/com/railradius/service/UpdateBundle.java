package com.railradius.service;

import com.railradius.util.PartFiles;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * The updates that the data refresh made of a store (#486), in one zip beside the store file, so that they are deployed
 * and rolled back with it. An entry's name says which region's version it belongs to and from which it updates:
 * {@code <region>.<version>.<from>.update}.
 */
@Slf4j
final class UpdateBundle {

    static final String FILE_NAME = "timetable-updates.zip";
    private static final Pattern UPDATE = Pattern.compile("([a-z0-9-]+)\\.([0-9a-f]+)\\.([0-9a-f]+)\\.update");

    /** A region's version and the updates to it. */
    record Region(String region, String version, List<TimetableUpdates.Update> updates) {}

    private UpdateBundle() {
    }

    static void write(Path zip, List<Region> regions) throws IOException {
        Path part = Files.createTempFile(zip.getParent(), "updates-", PartFiles.SUFFIX);
        try {
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(part))) {
                for (Region region : regions) {
                    for (TimetableUpdates.Update update : region.updates()) {
                        add(out, region.region() + "." + region.version() + "." + update.from()
                                + TimetableUpdates.UPDATE_SUFFIX, update.file());
                    }
                }
            }
            PartFiles.moveOver(part, zip);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /**
     * Writes into the directory what the zip holds for these versions, by region, in a format the engine of this build
     * reads ({@link TimetableUpdates#isReadable}). A region without an update that fits is left out; so is all of a zip
     * that is missing.
     */
    static Map<String, List<TimetableUpdates.Update>> extract(Path zip, Map<String, String> versions, Path directory)
            throws IOException {
        Map<String, List<TimetableUpdates.Update>> updates = new HashMap<>();
        if (!Files.isRegularFile(zip)) return updates;
        try (ZipFile in = new ZipFile(zip.toFile())) {
            for (ZipEntry entry : in.stream().toList()) {
                Matcher name = UPDATE.matcher(entry.getName());
                if (!name.matches() || !name.group(2).equals(versions.get(name.group(1)))) continue;
                TimetableUpdates.Kept update = file(in, entry, directory);
                if (update == null) continue;
                updates.computeIfAbsent(name.group(1), region -> new ArrayList<>()).add(new TimetableUpdates.Update(
                        name.group(3), update.version(), update.file(), update.sizeBytes()));
            }
        }
        return updates;
    }

    private static void add(ZipOutputStream out, String name, Path file) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        Files.copy(file, out);
        out.closeEntry();
    }

    /** The entry as a file named by its content; null if the engine can't read it. */
    private static TimetableUpdates.Kept file(ZipFile zip, ZipEntry entry, Path directory) throws IOException {
        Path part = Files.createTempFile(directory, "browser-data-", PartFiles.SUFFIX);
        try {
            try (InputStream in = zip.getInputStream(entry); OutputStream out = Files.newOutputStream(part)) {
                in.transferTo(out);
            }
            if (!TimetableUpdates.isReadable(part)) {
                log.warn("{} is of another format than this build reads", entry.getName());
                return null;
            }
            return TimetableUpdates.keep(part, directory);
        } finally {
            Files.deleteIfExists(part);
        }
    }
}
