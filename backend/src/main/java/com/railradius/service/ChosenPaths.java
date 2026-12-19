package com.railradius.service;

/**
 * The labels of the paths a search chose, each with its station, and per station as its {@link CompactResult} holds
 * them.
 */
final class ChosenPaths {

    /** Per station its chosen labels: positions {@code start[station]} up to {@code start[station + 1]}. */
    record ByStation(int[] start, int[] labels) {

        long sizeBytes() {
            return (long) (start.length + labels.length) * Integer.BYTES;
        }
    }

    private final IntList stations = new IntList();
    private final IntList labels = new IntList();

    void add(int station, int label) {
        stations.add(station);
        labels.add(label);
    }

    /** Each station's labels keep the order they were chosen in, which is by ascending transfers. */
    ByStation byStation(int stationCount) {
        int[] start = new int[stationCount + 1];
        for (int i = 0; i < stations.size(); i++) {
            start[stations.get(i) + 1]++;
        }
        for (int station = 0; station < stationCount; station++) {
            start[station + 1] += start[station];
        }
        int[] byStation = new int[labels.size()];
        int[] next = start.clone();
        for (int i = 0; i < labels.size(); i++) {
            byStation[next[stations.get(i)]++] = labels.get(i);
        }
        return new ByStation(start, byStation);
    }
}
