package com.railradius.service;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.railradius.dto.AdminLandscape;
import com.railradius.dto.AdminLandscape.StationPeak;
import com.railradius.dto.AdminLandscape.TrackStretch;
import com.railradius.service.LandscapeField.Grid;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;

/**
 * What the landscape page downloads (#464); the formats are in {@code docs/architecture/data-pipeline.md}. Heights:
 * a little-endian header and then each sample, quantised, as its difference to what its western, northern and
 * north-western neighbours predict (W + N - NW), all low bytes before all high bytes, which gzip packs well. Stations:
 * JSON of rows without names of fields.
 */
final class LandscapeFile {

    private static final int FORMAT = 1;
    private static final int HEADER_BYTES = 56;
    // Height 1 in quantised steps: at 4095 the relief's contours and slopes look as from the floats
    private static final int HEIGHT_STEPS = 4095;
    private static final int CHUNK_BYTES = 1 << 16;
    // A coarse sample is a block of this many cells, weighted around the fine sample at its place
    static final int COARSE_FACTOR = 4;
    private static final double[] COARSE_WEIGHTS = {0.125, 0.25, 0.25, 0.25, 0.125};
    private static final double DEGREE_STEPS = 1e5;
    private static final double TRACK_DEGREE_STEPS = 1e4;
    private static final double TENTHS = 10;

    record Heights(Grid grid, float[] values) {}

    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    record Station(String id, String name, double longitude, double latitude, double trainsPerDay, double aloneKm) {}

    /** points: longitude and latitude in turn. */
    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    record Stretch(double trainsPerDay, double[] points) {}

    record Stations(List<Station> stations, List<Stretch> stretches) {}

    private LandscapeFile() {
    }

    /** The heights for the first view: the same box in cells COARSE_FACTOR times as wide. */
    static Heights coarse(Heights full) {
        Grid fine = full.grid();
        Grid grid = new Grid(fine.left(), fine.top(), fine.cell() * COARSE_FACTOR, fine.width() / COARSE_FACTOR,
                fine.height() / COARSE_FACTOR, fine.cellKm() * COARSE_FACTOR);
        float[] values = new float[grid.width() * grid.height()];
        int reach = COARSE_WEIGHTS.length / 2;
        for (int row = 0; row < grid.height(); row++) {
            for (int column = 0; column < grid.width(); column++) {
                double sum = 0;
                for (int down = -reach; down <= reach; down++) {
                    int y = Math.clamp(row * COARSE_FACTOR + down, 0, fine.height() - 1);
                    for (int across = -reach; across <= reach; across++) {
                        int x = Math.clamp(column * COARSE_FACTOR + across, 0, fine.width() - 1);
                        sum += COARSE_WEIGHTS[down + reach] * COARSE_WEIGHTS[across + reach]
                                * full.values()[y * fine.width() + x];
                    }
                }
                values[row * grid.width() + column] = (float) sum;
            }
        }
        return new Heights(grid, values);
    }

    static void writeHeights(OutputStream out, Heights heights, double busiest) throws IOException {
        Grid grid = heights.grid();
        ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(FORMAT).putInt(grid.width()).putInt(grid.height()).putInt(HEIGHT_STEPS);
        header.putDouble(grid.left()).putDouble(grid.top()).putDouble(grid.cell()).putDouble(grid.cellKm());
        header.putDouble(busiest);
        out.write(header.array());
        // Twice over the floats rather than once into two more arrays of the grid's size
        writeDifferences(out, heights, 0);
        writeDifferences(out, heights, 8);
    }

    /** Of each difference the byte that begins at this bit. */
    private static void writeDifferences(OutputStream out, Heights heights, int shift) throws IOException {
        int width = heights.grid().width();
        float[] values = heights.values();
        byte[] chunk = new byte[CHUNK_BYTES];
        int filled = 0;
        for (int i = 0; i < values.length; i++) {
            boolean west = i % width != 0;
            boolean north = i >= width;
            int predicted = (west ? quantised(values[i - 1]) : 0) + (north ? quantised(values[i - width]) : 0)
                    - (west && north ? quantised(values[i - width - 1]) : 0);
            chunk[filled++] = (byte) (quantised(values[i]) - predicted >> shift);
            if (filled == chunk.length) {
                out.write(chunk);
                filled = 0;
            }
        }
        out.write(chunk, 0, filled);
    }

    private static int quantised(float height) {
        return Math.round(height * HEIGHT_STEPS);
    }

    /** The stations as {@code withAloneKm} leaves them, and the stretches without points closer than cellKm. */
    static void writeStations(OutputStream out, AdminLandscape landscape, double cellKm, ObjectMapper json) {
        List<Station> stations = LandscapeField.withAloneKm(landscape.getStations()).stream()
                .map(named -> station(named.station(), named.aloneKm()))
                .toList();
        List<Stretch> stretches = landscape.getStretches().stream()
                .map(stretch -> stretch(stretch, cellKm))
                .toList();
        json.writeValue(out, new Stations(stations, stretches));
    }

    private static Station station(StationPeak station, double aloneKm) {
        return new Station(station.getId(), station.getName(), rounded(station.getLongitude(), DEGREE_STEPS),
                rounded(station.getLatitude(), DEGREE_STEPS), rounded(station.getTrainsPerDay(), TENTHS),
                rounded(aloneKm, TENTHS));
    }

    private static Stretch stretch(TrackStretch stretch, double cellKm) {
        double[] points = LandscapeField.thinned(stretch.getPoints(), cellKm).stream()
                .flatMapToDouble(point -> Arrays.stream(new double[] {
                        rounded(point[0], TRACK_DEGREE_STEPS), rounded(point[1], TRACK_DEGREE_STEPS)}))
                .toArray();
        return new Stretch(rounded(stretch.getTrainsPerDay(), TENTHS), points);
    }

    private static double rounded(double value, double steps) {
        return Math.round(value * steps) / steps;
    }
}
