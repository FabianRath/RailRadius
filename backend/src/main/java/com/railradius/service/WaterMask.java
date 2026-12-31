package com.railradius.service;

import com.railradius.service.LandscapeField.Grid;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;

/**
 * The sea and large lakes under the landscape (#464), from the gzipped file that {@code scripts/water-mask.mjs} writes:
 * little-endian format, width and height (int32), left, top and cell (float64, Mercator units), then one bit per cell,
 * row by row, the lowest bit first, 1 for water.
 */
final class WaterMask {

    private static final int FORMAT = 1;
    private static final int HEADER_BYTES = 36;

    private WaterMask() {
    }

    /** Whether each sample of the grid lies on water, as the mask's nearest cell says; land outside the mask. */
    static boolean[] over(Path file, Grid grid) throws IOException {
        ByteBuffer mask;
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
            mask = ByteBuffer.wrap(in.readAllBytes()).order(ByteOrder.LITTLE_ENDIAN);
        }
        if (mask.limit() < HEADER_BYTES || mask.getInt(0) != FORMAT) {
            throw new IOException("Not a water mask of format " + FORMAT + ": " + file);
        }
        int width = mask.getInt(4);
        int height = mask.getInt(8);
        double left = mask.getDouble(12);
        double top = mask.getDouble(20);
        double cell = mask.getDouble(28);
        if (mask.limit() != HEADER_BYTES + (width * (long) height + 7) / 8) {
            throw new IOException("Water mask of the wrong size: " + file);
        }
        boolean[] water = new boolean[grid.width() * grid.height()];
        for (int row = 0; row < grid.height(); row++) {
            int maskRow = (int) Math.round((grid.top() + row * grid.cell() - top) / cell);
            if (maskRow < 0 || maskRow >= height) continue;
            for (int column = 0; column < grid.width(); column++) {
                int maskColumn = (int) Math.round((grid.left() + column * grid.cell() - left) / cell);
                if (maskColumn < 0 || maskColumn >= width) continue;
                int bit = maskRow * width + maskColumn;
                water[row * grid.width() + column] = (mask.get(HEADER_BYTES + (bit >> 3)) & 1 << (bit & 7)) != 0;
            }
        }
        return water;
    }
}
