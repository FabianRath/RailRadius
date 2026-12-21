package com.railradius.service;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

// Scratch: writes the search's static data as flat little-endian arrays for prototypes in other languages.
// args: store.bin today outDir [4w|all]: the search horizon's day masks, all (weekday x 6-week period) by default
final class FlatExport {
    public static void main(String[] args) throws Exception {
        TransitGraph graph = TransitGraph.withToday(LocalDate.parse(args[1]));
        graph.serve(new BinaryCacheStore(args[0]).load().orElseThrow());
        TimetableStore s = graph.served().store();
        Path out = Path.of(args[2]);
        Files.createDirectories(out);
        int stations = s.stations().size();
        int trips = s.tripCount();
        int events = s.eventCount();
        SearchHorizon horizon = SearchHorizon.parse(args.length > 3 ? args[3] : "all");
        long[] masks = s.dayPatterns().horizonMasks(horizon, (int) LocalDate.parse(args[1]).toEpochDay());
        // FLAT: 63-bit weekday x period masks; FL28: one bit per day of the 4-week horizon (#274)
        int magic = horizon == SearchHorizon.FOUR_WEEKS ? 0x464c3238 : 0x464c4154;
        try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(out.resolve("flat.bin")), 1 << 20)) {
            ints(o, new int[] {magic, stations, trips, events});
            int[] tfe = new int[trips + 1];
            for (int t = 0; t < trips; t++) tfe[t] = s.firstEvent(t);
            tfe[trips] = events;
            ints(o, tfe);
            int[] st = new int[events], dep = new int[events], arr = new int[events];
            byte[] leave = new byte[events];
            for (int e = 0; e < events; e++) {
                st[e] = s.station(e);
                dep[e] = s.departureSeconds(e);
                arr[e] = s.arrivalSeconds(e);
                leave[e] = (byte) (s.boardLegMinutes(e) != TimetableStore.RIDE_ENDS ? 1 : 0);
            }
            ints(o, st);
            ints(o, dep);
            ints(o, arr);
            o.write(leave);
            long[] tm = new long[trips];
            for (int t = 0; t < trips; t++) tm[t] = masks[s.dayPattern(t)];
            ByteBuffer b = ByteBuffer.allocate(trips * 8).order(ByteOrder.LITTLE_ENDIAN);
            b.asLongBuffer().put(tm);
            o.write(b.array());
        }
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out.resolve("stations.txt")))) {
            for (int i = 0; i < stations; i++) w.println(s.stations().id(i));
        }
        System.out.println("stations " + stations + " trips " + trips + " events " + events);
    }

    private static void ints(OutputStream o, int[] a) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(a.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        b.asIntBuffer().put(a);
        o.write(b.array());
    }
}
