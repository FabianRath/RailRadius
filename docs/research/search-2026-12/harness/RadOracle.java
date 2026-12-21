package com.railradius.service;

import com.railradius.util.ResourceLines;
import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;

// Scratch benchmark: store-file set today reps maxTransfers [fingerprintOut]
final class RadOracle {
    public static void main(String[] args) throws Exception {
        TransitGraph graph = TransitGraph.withToday(LocalDate.parse(args[2]));
        long t0 = System.currentTimeMillis();
        graph.serve(new BinaryCacheStore(args[0]).load().orElseThrow());
        System.out.println("load ms " + (System.currentTimeMillis() - t0) + " store MB " + graph.served().store().sizeBytes() / 1e6);
        List<String> starts = Files.readAllLines(Path.of(args[1])).stream().filter(l -> !l.isBlank()).toList();
        int reps = Integer.parseInt(args[3]);
        int maxT = Integer.parseInt(args[4]);
        CompactReachabilitySearch search = new CompactReachabilitySearch(graph);
        Writer fp = args.length > 5 && !args[5].equals("-") ? new BufferedWriter(new OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(Path.of(args[5]))), StandardCharsets.UTF_8)) : null;
        double[][] ms = new double[starts.size()][reps];
        for (int r = 0; r < reps; r++) {
            for (int s = 0; s < starts.size(); s++) {
                long n0 = System.nanoTime();
                CompactResult result = search.search(starts.get(s), maxT, 0, 180,
                        CompactReachabilitySearch.NO_DEADLINE, p -> {});
                ms[s][r] = (System.nanoTime() - n0) / 1e6;
                if (fp != null && r == 0) {
                    Map<String, List<CompactResult.PathSummary>> by = new TreeMap<>();
                    result.forEachStation(by::put);
                    fp.write("## " + starts.get(s) + "\n");
                    for (var e : by.entrySet()) {
                        StringBuilder sb = new StringBuilder(e.getKey());
                        for (var p : e.getValue()) sb.append(' ').append(p.transfers()).append(':').append(p.durationMinutes());
                        fp.write(sb.append('\n').toString());
                    }
                }
            }
        }
        if (fp != null) fp.close();
        List<Double> best = new ArrayList<>();
        for (int s = 0; s < starts.size(); s++) {
            double[] v = ms[s].clone();
            Arrays.sort(v);
            best.add(v[0]);
            System.out.printf("%-45s min %8.1f med %8.1f%n", starts.get(s), v[0], v[v.length / 2]);
        }
        double[] b = best.stream().mapToDouble(d -> d).sorted().toArray();
        System.out.printf("p50 %.1f p95 %.1f sum %.1f%n", b[b.length / 2], b[(int) Math.ceil(b.length * 0.95) - 1],
                Arrays.stream(b).sum());
    }
}
