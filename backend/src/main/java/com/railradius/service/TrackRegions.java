package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** The parts of the planet whose track belongs to the {@link TrackNetwork}: boxes from scripts/track-regions.txt. */
record TrackRegions(List<Box> boxes) {

    /** Its sides, which belong to it, in 1e-7 degrees. */
    record Box(int westE7, int southE7, int eastE7, int northE7) {}

    private static final int SIDES = 4;

    /** Reads a region per line: its name, then west,south,east,north in degrees. */
    static TrackRegions read(Path file) {
        return new TrackRegions(ResourceLines.read(file).stream().map(line -> {
            int[] sides = Arrays.stream(line.substring(line.indexOf(' ') + 1).split(","))
                    .mapToInt(degrees -> (int) Math.round(Double.parseDouble(degrees) * TrackNetwork.E7)).toArray();
            if (sides.length != SIDES) throw new IllegalArgumentException("No box in line: " + line);
            return new Box(sides[0], sides[1], sides[2], sides[3]);
        }).toList());
    }

    boolean contain(int latE7, int lonE7) {
        for (Box box : boxes) {
            if (lonE7 >= box.westE7 && lonE7 <= box.eastE7 && latE7 >= box.southE7 && latE7 <= box.northE7) return true;
        }
        return false;
    }
}
