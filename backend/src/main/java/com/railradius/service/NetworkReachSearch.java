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
 * reached already with fewer changes. The lines without timetable (#297) take part, but a station that timetabled lines
 * alone reach with as few changes gets such a path. Each station keeps the first ride that reached it, so its result is
 * a {@link CompactResult} with one path per station and no minutes, which the cache, the stream and the journeys take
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
        Reach reach = new Reach(patternsOf(served.lines()));
        served.lines().stationIndex(startId).ifPresent(start -> {
            reach.start = start;
            reach.timedFrontier.add(start);
            for (int transfers = 0; transfers <= maxTransfers && reach.hasFrontier(); transfers++) {
                Map<String, CompactResult.PathSummary> added = reach.round(transfers);
                if (!added.isEmpty()) roundPaths.accept(added);
            }
        });
        log.info("  Search stats (network): {} stations on {} boarded lines in {} ms", reach.labelStation.size() + 1,
                reach.boardings, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        return reach.result(served, startId, maxTransfers);
    }

    private StopPatterns patternsOf(LineNetwork network) {
        StopPatterns current = patterns;
        if (current != null && current.network() == network) return current;
        synchronized (this) {
            if (patterns == null || patterns.network() != network) {
                long startMs = System.currentTimeMillis();
                patterns = StopPatterns.of(network);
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
        private final LineNetwork network;
        private final int[] labelOf;
        private final int[] boardedOffset;
        // The pass in which each pattern was last boarded, so a pass keeps the stop it was boarded at before
        private final int[] boardedPass;
        private int passes;
        private int start = CompactResult.NO_LABEL;
        // The stations the round before reached first: by timetabled lines alone, and with one without timetable
        private IntList timedFrontier = new IntList();
        private IntList untimedFrontier = new IntList();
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
            this.network = lines.network();
            labelOf = new int[network.stationCount()];
            Arrays.fill(labelOf, CompactResult.NO_LABEL);
            boardedOffset = new int[lines.patternCount()];
            Arrays.fill(boardedOffset, Integer.MAX_VALUE);
            boardedPass = new int[lines.patternCount()];
        }

        boolean hasFrontier() {
            return timedFrontier.size() + untimedFrontier.size() > 0;
        }

        /**
         * Rides on from the stations the round before reached; the stations reached first are next. Timetabled lines
         * after timetabled paths go first, so a station only gets a path with a line without timetable where none of
         * timetabled lines alone has as few changes.
         */
        Map<String, CompactResult.PathSummary> round(int transfers) {
            IntList timed = timedFrontier;
            IntList untimed = untimedFrontier;
            timedFrontier = new IntList();
            untimedFrontier = new IntList();
            Map<String, CompactResult.PathSummary> added = new HashMap<>();
            pass(timed, 0, lines.timedPatternCount(), transfers, timedFrontier, added);
            pass(timed, lines.timedPatternCount(), lines.patternCount(), transfers, untimedFrontier, added);
            pass(untimed, 0, lines.patternCount(), transfers, untimedFrontier, added);
            return added;
        }

        /** Boards the patterns from firstPattern to before endPattern at the stations and rides them. */
        private void pass(IntList frontier, int firstPattern, int endPattern, int transfers, IntList reached,
                          Map<String, CompactResult.PathSummary> added) {
            passes++;
            IntList boarded = new IntList();
            IntList earlierOffsets = new IntList();
            for (int i = 0; i < frontier.size(); i++) {
                int station = frontier.get(i);
                for (int position = lines.stopsStart(station); position < lines.stopsEnd(station); position++) {
                    int pattern = lines.patternAt(position);
                    if (pattern < firstPattern || pattern >= endPattern) continue;
                    int offset = lines.offsetAt(position);
                    if (offset >= boardedOffset[pattern] || !network.mayBoard(lines.event(pattern, offset))) continue;
                    if (boardedPass[pattern] != passes) {
                        boardedPass[pattern] = passes;
                        boarded.add(pattern);
                        earlierOffsets.add(boardedOffset[pattern]);
                    }
                    boardedOffset[pattern] = offset;
                }
            }
            boardings += boarded.size();
            for (int i = 0; i < boarded.size(); i++) {
                ride(boarded.get(i), earlierOffsets.get(i), transfers, reached, added);
            }
        }

        private void ride(int pattern, int earlierOffset, int transfers, IntList reached,
                          Map<String, CompactResult.PathSummary> added) {
            int boardOffset = boardedOffset[pattern];
            int previous = labelOf[lines.station(pattern, boardOffset)];
            int end = Math.min(earlierOffset, lines.length(pattern));
            for (int offset = boardOffset + 1; offset < end; offset++) {
                int station = lines.station(pattern, offset);
                if (station == start || labelOf[station] != CompactResult.NO_LABEL
                        || !network.mayAlight(lines.event(pattern, offset))) continue;
                labelOf[station] = addLabel(station, pattern, boardOffset, offset, previous, transfers);
                reached.add(station);
                added.put(network.stationId(station),
                        new CompactResult.PathSummary(transfers, 0, false, reached == untimedFrontier));
            }
        }

        private int addLabel(int station, int pattern, int boardOffset, int alightOffset, int previous,
                             int transfers) {
            int trip = network.tripOf(lines.event(pattern, boardOffset));
            int firstEvent = network.firstEvent(trip);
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
            return new CompactResult(served, graph, graph.todayEpochDay(), SearchHorizon.FOUR_WEEKS, startId, labels,
                    chosen.byStation(network.stationCount()), maxTransfers);
        }
    }
}
