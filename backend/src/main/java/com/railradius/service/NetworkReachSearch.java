package com.railradius.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The network reach (#281): every station the lines reach from a start with at most a number of changes, ignoring
 * times and days. A line is a {@link StopPatterns} pattern; staying on it is never a change, and a change is possible
 * at any station two patterns share, merged stations included. A breadth-first search with a round per change count,
 * like the timed search's rounds: round k boards every pattern at the stations round k − 1 reached first, each at its
 * earliest such stop, and rides it to the stop where an earlier round boarded it, as every stop after that one was
 * reached already with fewer changes. Each station keeps the first ride that reached it, so its result is a
 * {@link CompactResult} with one path per station and no minutes, which the cache, the stream and the journeys take
 * like a timed one.
 */
@Component
@Slf4j
public class NetworkReachSearch {

    private final TransitGraph graph;
    // Of the store served when the last search ran; built by the first search on a store
    private volatile StopPatterns patterns;

    public NetworkReachSearch(TransitGraph graph) {
        this.graph = graph;
    }

    /**
     * Per station the path with the fewest changes, the start station's empty path included. After each round,
     * roundPaths gets the stations it reached.
     */
    CompactResult search(String startId, int maxTransfers,
                         Consumer<Map<String, CompactResult.PathSummary>> roundPaths) {
        long startNanos = System.nanoTime();
        ServedGraph served = graph.served();
        Reach reach = new Reach(patternsOf(served.store()));
        served.store().stations().indexOf(startId).ifPresent(start -> {
            reach.start = start;
            reach.frontier.add(start);
            for (int transfers = 0; transfers <= maxTransfers && reach.frontier.size() > 0; transfers++) {
                Map<String, CompactResult.PathSummary> added = reach.round(transfers);
                if (!added.isEmpty()) roundPaths.accept(added);
            }
        });
        log.info("  Search stats (network): {} stations on {} boarded lines in {} ms", reach.labelStation.size() + 1,
                reach.boardings, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        return reach.result(served, startId, maxTransfers);
    }

    private StopPatterns patternsOf(TimetableStore store) {
        StopPatterns current = patterns;
        if (current != null && current.store() == store) return current;
        synchronized (this) {
            if (patterns == null || patterns.store() != store) {
                long startMs = System.currentTimeMillis();
                patterns = StopPatterns.of(store);
                log.info("Network reach lines built in {} ms: {} stop patterns, {}",
                        System.currentTimeMillis() - startMs, patterns.patternCount(),
                        String.format("%.1f MB", patterns.sizeBytes() / 1e6));
            }
            return patterns;
        }
    }

    /** One search's state: per station its label, per pattern the earliest stop it was boarded at. */
    private final class Reach {

        private final StopPatterns lines;
        private final TimetableStore store;
        private final int[] labelOf;
        private final int[] boardedOffset;
        // The round in which each pattern was last boarded, so a round keeps the stop it was boarded at before
        private final int[] boardedRound;
        private int start = CompactResult.NO_LABEL;
        private IntList frontier = new IntList();
        private long boardings;
        // The labels: per label its station, the ride that reached it and the label it boarded from
        private final IntList labelStation = new IntList();
        private final IntList labelTrip = new IntList();
        private final IntList labelPrevious = new IntList();
        private final IntList labelBoardIdx = new IntList();
        private final IntList labelAlightIdx = new IntList();
        private final IntList labelTransfers = new IntList();

        Reach(StopPatterns lines) {
            this.lines = lines;
            this.store = lines.store();
            labelOf = new int[store.stations().size()];
            Arrays.fill(labelOf, CompactResult.NO_LABEL);
            boardedOffset = new int[lines.patternCount()];
            Arrays.fill(boardedOffset, Integer.MAX_VALUE);
            boardedRound = new int[lines.patternCount()];
            Arrays.fill(boardedRound, -1);
        }

        /** Boards the patterns at the frontier's stations and rides them; the stations reached first are next. */
        Map<String, CompactResult.PathSummary> round(int transfers) {
            IntList boarded = new IntList();
            IntList earlierOffsets = new IntList();
            for (int i = 0; i < frontier.size(); i++) {
                int station = frontier.get(i);
                for (int position = lines.stopsStart(station); position < lines.stopsEnd(station); position++) {
                    int pattern = lines.patternAt(position);
                    int offset = lines.offsetAt(position);
                    if (offset >= boardedOffset[pattern]) continue;
                    if (boardedRound[pattern] != transfers) {
                        boardedRound[pattern] = transfers;
                        boarded.add(pattern);
                        earlierOffsets.add(boardedOffset[pattern]);
                    }
                    boardedOffset[pattern] = offset;
                }
            }
            boardings += boarded.size();
            frontier = new IntList();
            Map<String, CompactResult.PathSummary> added = new HashMap<>();
            for (int i = 0; i < boarded.size(); i++) {
                ride(boarded.get(i), earlierOffsets.get(i), transfers, added);
            }
            return added;
        }

        private void ride(int pattern, int earlierOffset, int transfers, Map<String, CompactResult.PathSummary> added) {
            int boardOffset = boardedOffset[pattern];
            int previous = labelOf[lines.station(pattern, boardOffset)];
            int end = Math.min(earlierOffset, lines.length(pattern));
            for (int offset = boardOffset + 1; offset < end; offset++) {
                int station = lines.station(pattern, offset);
                if (station == start || labelOf[station] != CompactResult.NO_LABEL) continue;
                labelOf[station] = addLabel(station, pattern, boardOffset, offset, previous, transfers);
                frontier.add(station);
                added.put(store.stations().id(station), new CompactResult.PathSummary(transfers, 0, false));
            }
        }

        private int addLabel(int station, int pattern, int boardOffset, int alightOffset, int previous,
                             int transfers) {
            int trip = store.tripOf(lines.event(pattern, boardOffset));
            int firstEvent = store.firstEvent(trip);
            labelStation.add(station);
            labelTrip.add(trip);
            labelPrevious.add(previous);
            labelBoardIdx.add(lines.event(pattern, boardOffset) - firstEvent);
            labelAlightIdx.add(lines.event(pattern, alightOffset) - firstEvent);
            labelTransfers.add(transfers);
            return labelStation.size() - 1;
        }

        CompactResult result(ServedGraph served, String startId, int maxTransfers) {
            int count = labelStation.size();
            short[] boardIdx = new short[count];
            short[] alightIdx = new short[count];
            byte[] transfers = new byte[count];
            ChosenPaths chosen = new ChosenPaths();
            for (int label = 0; label < count; label++) {
                boardIdx[label] = (short) labelBoardIdx.get(label);
                alightIdx[label] = (short) labelAlightIdx.get(label);
                transfers[label] = (byte) labelTransfers.get(label);
                chosen.add(labelStation.get(label), label);
            }
            CompactResult.Labels labels = new CompactResult.Labels(labelTrip.toArray(), labelPrevious.toArray(),
                    new int[count], boardIdx, alightIdx, transfers);
            // Its paths have no days, so the horizon changes nothing
            return new CompactResult(served, graph, SearchHorizon.FOUR_WEEKS, startId, labels,
                    chosen.byStation(store.stations().size()), maxTransfers);
        }
    }
}
