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

    public BestGzipOutputStream(OutputStream out) throws IOException {
        super(out);
        def.setLevel(Deflater.BEST_COMPRESSION);
    }
}
