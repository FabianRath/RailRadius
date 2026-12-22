package com.railradius.util;

/** A feed's zip is {@code gtfs_<source>.zip}; the source names its stop IDs (see {@link StopIds}). */
public final class FeedFiles {

    // Sources in gtfs-feeds.txt never hold it, so a part's feed is unambiguous
    private static final char PART_SEPARATOR = '.';

    private FeedFiles() {}

    public static boolean isZip(String fileName) {
        return fileName.toLowerCase().endsWith(".zip");
    }

    /** {@code gtfs_germany.zip} -> {@code germany}; a zip without the prefix is its own source. */
    public static String source(String zipFileName) {
        return zipFileName.replaceFirst("(?i)\\.zip$", "").replaceFirst("(?i)^gtfs_", "");
    }

    public static String zipName(String source) {
        return "gtfs_" + source + ".zip";
    }

    /**
     * The source of one part of a feed published as a zip of GTFS zips (#244): {@code victoria} and {@code 2} ->
     * {@code victoria.2}, saved as {@code gtfs_victoria.2.zip}.
     */
    public static String partSource(String feed, String part) {
        return feed + PART_SEPARATOR + part;
    }

    /** The feed of {@code gtfs-feeds.txt} a source belongs to: the source itself, or a part's feed. */
    public static String feed(String source) {
        int separatorIdx = source.indexOf(PART_SEPARATOR);
        return separatorIdx < 0 ? source : source.substring(0, separatorIdx);
    }

    /** The feed of {@code gtfs-feeds.txt} a zip belongs to: {@code gtfs_victoria.2.zip} -> {@code victoria}. */
    public static String feedOfZip(String zipFileName) {
        return feed(source(zipFileName));
    }
}
