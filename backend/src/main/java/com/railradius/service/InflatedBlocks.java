package com.railradius.service;

import java.io.IOException;
import java.io.InputStream;

/**
 * A file of a zip in large blocks, each read into the same buffer. A block leaves room in front of its data for the row
 * that the block before cut off, and a byte behind it.
 */
final class InflatedBlocks implements AutoCloseable {

    private static final int HEADROOM = 1 << 16;
    private static final int DATA_BYTES = 1 << 19;

    private final InputStream in;
    private final int headroom;
    private final byte[] buffer;
    private boolean finished;

    InflatedBlocks(InputStream in) {
        this(in, HEADROOM, DATA_BYTES);
    }

    /** With blocks of dataBytes behind a free headroom, small ones for tests. */
    InflatedBlocks(InputStream in, int headroom, int dataBytes) {
        this.in = in;
        this.headroom = headroom;
        this.buffer = new byte[headroom + dataBytes + 1];
    }

    /** Where a block's data starts. */
    int headroom() {
        return headroom;
    }

    /** Holds the data of the block read last, from {@link #headroom} on. */
    byte[] buffer() {
        return buffer;
    }

    /** Reads the next block; where its data ends, or -1 at the end of the file. */
    int next() throws IOException {
        if (finished) return -1;
        int end = headroom + in.readNBytes(buffer, headroom, buffer.length - headroom - 1);
        finished = end == headroom;
        return finished ? -1 : end;
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
