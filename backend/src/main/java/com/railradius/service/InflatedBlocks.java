package com.railradius.service;

import java.io.IOException;
import java.io.InputStream;

/**
 * A file of a zip in large blocks. Each block leaves room in front of its data for the row that the block before cut
 * off, and a byte behind it.
 */
final class InflatedBlocks implements AutoCloseable {

    private static final int HEADROOM = 1 << 16;
    private static final int DATA_BYTES = 1 << 19;

    /** Data from {@link #headroom} to before end. */
    record Block(byte[] bytes, int end) {}

    private final InputStream in;
    private final int headroom;
    private final int dataBytes;
    private byte[] free;
    private boolean finished;

    InflatedBlocks(InputStream in) {
        this(in, HEADROOM, DATA_BYTES);
    }

    /** With blocks of dataBytes behind a free headroom, small ones for tests. */
    InflatedBlocks(InputStream in, int headroom, int dataBytes) {
        this.in = in;
        this.headroom = headroom;
        this.dataBytes = dataBytes;
    }

    /** Where a block's data starts. */
    int headroom() {
        return headroom;
    }

    /** The next block, or null at the end of the file. */
    Block next() throws IOException {
        if (finished) return null;
        byte[] array = free == null ? new byte[headroom + dataBytes + 1] : free;
        free = null;
        int end = headroom + in.readNBytes(array, headroom, dataBytes);
        finished = end == headroom;
        return finished ? null : new Block(array, end);
    }

    /** Takes back the array of a block that was read. */
    void recycle(byte[] array) {
        free = array;
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
