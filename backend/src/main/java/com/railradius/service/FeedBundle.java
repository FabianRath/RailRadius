package com.railradius.service;

import com.railradius.util.FeedFiles;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * A feed published as a zip of GTFS zips, one per mode, instead of GTFS files (Transport Victoria's, #244). The
 * downloader unpacks the parts with rail routes into zips of their own, which the loader reads like any feed.
 */
final class FeedBundle {

    private static final String ZIP_SUFFIX = ".zip";
    // A part's own file name when it says nothing, as each of Victoria's "<mode>/google_transit.zip"
    private static final String GENERIC_PART_FILE = "/google_transit";
    private static final Pattern NOT_NAME_CHARACTERS = Pattern.compile("[^A-Za-z0-9-]+");

    /** {@code name} is what the part's source is made from: its path, e.g. {@code 2} for {@code 2/google_transit.zip}. */
    record Part(String name, ZipEntry entry) {}

    private FeedBundle() {}

    /** The zip's parts; empty if it is a GTFS feed itself or holds no zip. */
    static List<Part> parts(ZipFile zipFile) {
        if (GtfsCsvReader.findEntry(zipFile, "routes.txt").isPresent()) return List.of();
        return zipFile.stream()
                .filter(entry -> !entry.isDirectory() && FeedFiles.isZip(entry.getName()))
                .map(entry -> new Part(partName(entry.getName()), entry))
                .toList();
    }

    static void extract(ZipFile zipFile, Part part, Path target) throws IOException {
        try (InputStream content = zipFile.getInputStream(part.entry())) {
            Files.copy(content, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String partName(String entryName) {
        String path = entryName.substring(0, entryName.length() - ZIP_SUFFIX.length());
        if (path.endsWith(GENERIC_PART_FILE)) path = path.substring(0, path.length() - GENERIC_PART_FILE.length());
        return NOT_NAME_CHARACTERS.matcher(path).replaceAll("-");
    }
}
