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
 * The packed files and updates that the data refresh made of a store (#486), in one zip beside the store file, so that
 * they are deployed and rolled back with it. An entry's name says which region's version it belongs to:
 * {@code <region>.<version>.pack}, and {@code <region>.<version>.<from>.update} for the update from an earlier one.
 */
@Slf4j
final class PackedBundle {

    static final String FILE_NAME = "packed-timetables.zip";
    private static final Pattern PACK = Pattern.compile("([a-z0-9-]+)\\.([0-9a-f]+)\\.pack");
    private static final Pattern UPDATE = Pattern.compile("([a-z0-9-]+)\\.([0-9a-f]+)\\.([0-9a-f]+)\\.update");

    /** A region's version and the files made of it. */
    record Region(String region, String version, PackedTimetables.Made made) {}

    private PackedBundle() {
    }

    static void write(Path zip, List<Region> regions) throws IOException {
        Path part = Files.createTempFile(zip.getParent(), "packed-", PartFiles.SUFFIX);
        try {
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(part))) {
                for (Region region : regions) {
                    String name = region.region() + "." + region.version();
                    add(out, name + PackedTimetables.PACKED_SUFFIX, region.made().packed().file());
                    for (PackedTimetables.Update update : region.made().updates()) {
                        add(out, name + "." + update.from() + PackedTimetables.UPDATE_SUFFIX, update.file());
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
     * reads ({@link PackedTimetables#isReadable}). A region without a packed file that fits is left out; so is all of a
     * zip that is missing.
     */
    static Map<String, PackedTimetables.Made> extract(Path zip, Map<String, String> versions, Path directory)
            throws IOException {
        Map<String, PackedTimetables.Made> made = new HashMap<>();
        if (!Files.isRegularFile(zip)) return made;
        try (ZipFile in = new ZipFile(zip.toFile())) {
            List<? extends ZipEntry> entries = in.stream().toList();
            for (ZipEntry entry : entries) {
                Matcher name = PACK.matcher(entry.getName());
                if (!name.matches() || !name.group(2).equals(versions.get(name.group(1)))) continue;
                PackedTimetables.Packed packed = file(in, entry, directory, PackedTimetables.PACKED_SUFFIX);
                if (packed != null) made.put(name.group(1), new PackedTimetables.Made(packed, new ArrayList<>()));
            }
            for (ZipEntry entry : entries) {
                Matcher name = UPDATE.matcher(entry.getName());
                if (!name.matches() || !made.containsKey(name.group(1))
                        || !name.group(2).equals(versions.get(name.group(1)))) {
                    continue;
                }
                PackedTimetables.Packed update = file(in, entry, directory, PackedTimetables.UPDATE_SUFFIX);
                if (update == null) continue;
                made.get(name.group(1)).updates().add(new PackedTimetables.Update(name.group(3), update.version(),
                        update.file(), update.sizeBytes()));
            }
        }
        return made;
    }

    private static void add(ZipOutputStream out, String name, Path file) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        Files.copy(file, out);
        out.closeEntry();
    }

    /** The entry as a file named by its content; null if the engine can't read it. */
    private static PackedTimetables.Packed file(ZipFile zip, ZipEntry entry, Path directory, String suffix)
            throws IOException {
        Path part = Files.createTempFile(directory, "browser-data-", PartFiles.SUFFIX);
        try {
            try (InputStream in = zip.getInputStream(entry); OutputStream out = Files.newOutputStream(part)) {
                in.transferTo(out);
            }
            if (!PackedTimetables.isReadable(part, suffix)) {
                log.warn("{} is of another format than this build reads", entry.getName());
                return null;
            }
            return PackedTimetables.keep(part, directory, suffix);
        } finally {
            Files.deleteIfExists(part);
        }
    }
}
