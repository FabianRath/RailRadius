package com.railradius.util;

import java.io.IOException;
import java.io.OutputStream;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/**
 * Gzip at the slowest, smallest level: for content built once per served graph and sent to every browser, such as
 * the browser data file and the station labels.
 */
public final class BestGzipOutputStream extends GZIPOutputStream {

    // The default of 512 bytes is as many writes per file
    private static final int BUFFER_BYTES = 1 << 16;

    public BestGzipOutputStream(OutputStream out) throws IOException {
        super(out, BUFFER_BYTES);
        def.setLevel(Deflater.BEST_COMPRESSION);
    }
}
