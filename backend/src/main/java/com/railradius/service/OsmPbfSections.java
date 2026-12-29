package com.railradius.service;

import lombok.extern.slf4j.Slf4j;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Consumer;

/**
 * Reads the nodes, ways or relations of a sorted .osm.pbf file without reading the rest of it. The format has no
 * index, but its blocks are independent and sorted by type, so where each type begins is found by bisection: from a
 * guessed place, the next block header is searched for. A file that is not sorted fails the read, unless any order is
 * allowed: then one that does not say it is sorted, as "osmium merge" leaves it, is read whole for every type.
 * Blocks are decoded on the JDK's common pool, as the reads run in plain mains without a Spring context (#143).
 */
@Slf4j
final class OsmPbfSections implements Closeable {

    /** In file order. */
    enum Type { NODE, WAY, RELATION }

    /** Turns a block into what is needed of it, on any thread. */
    interface Decoder<T> {
        T decode(OsmPbfBlock block) throws IOException;
    }

    /** What the header block of a sorted file says. */
    static final String SORTED = "Sort.Type_then_ID";
    private static final int HEADER_OPTIONAL_FEATURES = 5;
    // "OSMData" as the first field of a block header, after the header's length
    private static final byte[] DATA_HEADER = {0x0a, 7, 'O', 'S', 'M', 'D', 'a', 't', 'a'};
    private static final int HEADER_TYPE = 1, HEADER_DATA_SIZE = 3;
    private static final int MAX_HEADER_BYTES = 64 << 10, MAX_BLOB_BYTES = 32 << 20;
    // Read in one go: large, so that the disk reads on without a seek, and so a few blocks (2 MB each in a planet)
    private static final int CHUNK_BYTES = 8 << 20;
    // Below this many chunks the last steps to a border go from block to block
    private static final int WALK_CHUNKS = 4;
    private static final int MAX_IN_FLIGHT = 2 * Math.max(1, ForkJoinPool.getCommonPoolParallelism());
    private static final int MB = 1_000_000;

    private final FileChannel channel;
    private final long fileSize;
    private final int chunkBytes;
    // Reused, as their arrays take megabytes: chunks of the file, and the blocks inflated from them
    private final Deque<byte[]> spareBuffers = new ArrayDeque<>();
    private final Queue<OsmPbfBlock> spareBlocks = new ConcurrentLinkedQueue<>();
    // For the search for the borders, on the constructor's thread
    private final OsmPbfBlock probe = new OsmPbfBlock();
    // Where each type begins, and the end of the file
    private final long[] borders = new long[Type.values().length + 1];
    private final byte[] headerBlob;
    // Every type anywhere in the file
    private final boolean mixed;

    /** A chunk of the file on its way: its buffer is reused once its blocks' results are handed over. */
    private record Chunk<T>(byte[] buffer, CompletableFuture<List<T>> results) {}

    /** A block's place in the file. */
    private record Blob(long start, int headerBytes, int dataBytes) {
        long dataStart() {
            return start + headerBytes;
        }

        long end() {
            return start + headerBytes + dataBytes;
        }
    }

    /** For a file that has to be sorted. */
    OsmPbfSections(Path file) throws IOException {
        this(file, CHUNK_BYTES, false);
    }

    /** With chunks of another size: smaller ones when much is kept of every block, or for a test's small files. */
    OsmPbfSections(Path file, int chunkBytes, boolean anyOrder) throws IOException {
        this.chunkBytes = chunkBytes;
        this.channel = FileChannel.open(file);
        try {
            this.fileSize = channel.size();
            Blob header = blobAt(0, OsmPbfEncoder.HEADER_BLOB);
            this.headerBlob = read(header.dataStart(), header.dataBytes());
            this.mixed = !isSorted(headerBlob);
            // Not every read passes over the whole file, so an unsorted one would not always be noticed later
            if (mixed && !anyOrder) {
                throw new IOException("The file is not marked as sorted: run osmium sort on it first");
            }
            borders[Type.NODE.ordinal()] = header.end();
            borders[Type.values().length] = fileSize;
            if (!mixed) findBorders(header.end());
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /** The file's header block, still compressed. */
    byte[] headerBlob() {
        return headerBlob;
    }

    /**
     * Reads the blocks of a type in file order on this thread, decodes them on the pool, and hands over the results in
     * file order on this thread.
     */
    <T> void each(Type type, Decoder<T> decoder, Consumer<T> action) throws IOException {
        long position = mixed ? borders[0] : borders[type.ordinal()];
        long end = mixed ? fileSize : borders[type.ordinal() + 1];
        Deque<Chunk<T>> inFlight = new ArrayDeque<>();
        while (position < end) {
            byte[] chunk = spareBuffers.isEmpty() ? new byte[chunkBytes] : spareBuffers.removeFirst();
            int length = (int) Math.min(chunk.length, end - position);
            read(position, chunk, length);
            List<Blob> blobs = blobsIn(chunk, position, length);
            if (blobs.isEmpty()) {
                // A block larger than a chunk gets a buffer of its own size, so later chunks stay small
                spareBuffers.addFirst(chunk);
                Blob large = blobAt(position);
                chunk = read(position, large.headerBytes() + large.dataBytes());
                blobs = List.of(large);
            }
            byte[] buffer = chunk;
            List<Blob> whole = blobs;
            long chunkStart = position;
            inFlight.addLast(new Chunk<>(buffer,
                    CompletableFuture.supplyAsync(() -> decode(type, buffer, chunkStart, whole, decoder))));
            position = blobs.getLast().end();
            while (!inFlight.isEmpty()
                    && (inFlight.size() == MAX_IN_FLIGHT || inFlight.getFirst().results().isDone())) {
                handOn(inFlight.removeFirst(), action);
            }
        }
        while (!inFlight.isEmpty()) handOn(inFlight.removeFirst(), action);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    private static boolean isSorted(byte[] headerBlob) throws IOException {
        ProtobufCursor header = new ProtobufCursor(OsmPbfBlock.inflated(headerBlob));
        boolean sorted = false;
        while (header.next()) {
            if (header.field() == HEADER_OPTIONAL_FEATURES) {
                sorted |= SORTED.equals(new String(header.bytes(), StandardCharsets.UTF_8));
            } else {
                header.skip();
            }
        }
        return sorted;
    }

    private <T> void handOn(Chunk<T> chunk, Consumer<T> action) throws IOException {
        try {
            chunk.results().join().forEach(action);
        } catch (CompletionException e) {
            if (e.getCause() instanceof UncheckedIOException io) throw io.getCause();
            throw new IOException("Reading a block failed", e.getCause());
        }
        if (chunk.buffer().length == chunkBytes) spareBuffers.addFirst(chunk.buffer());
    }

    /** Throws unchecked, so it can run as a pool task; {@link #handOn} turns it back into the IOException. */
    private <T> List<T> decode(Type type, byte[] buffer, long chunkStart, List<Blob> blobs, Decoder<T> decoder) {
        List<T> results = new ArrayList<>(blobs.size());
        OsmPbfBlock spare = spareBlocks.poll();
        OsmPbfBlock block = spare == null ? new OsmPbfBlock() : spare;
        try {
            for (Blob blob : blobs) {
                block.read(buffer, (int) (blob.dataStart() - chunkStart), blob.dataBytes());
                if (!mixed && typeOf(block) != type) {
                    throw new IOException("A block of type " + typeOf(block) + " among the " + type + " blocks at "
                            + blob.start() + ": the file is not sorted by type");
                }
                results.add(decoder.decode(block));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        spareBlocks.add(block);
        return results;
    }

    /** The one type of the block's groups. */
    private static Type typeOf(OsmPbfBlock block) throws IOException {
        Type type = null;
        ProtobufCursor group = new ProtobufCursor();
        for (int g = 0; g < block.groupCount(); g++) {
            if (!block.group(g, group).next()) continue;
            Type groupType = switch (group.field()) {
                case OsmPbfBlock.GROUP_NODE, OsmPbfBlock.GROUP_DENSE -> Type.NODE;
                case OsmPbfBlock.GROUP_WAY -> Type.WAY;
                case OsmPbfBlock.GROUP_RELATION -> Type.RELATION;
                default -> throw new IOException("A block with a group of unknown type " + group.field());
            };
            if (type != null && type != groupType) throw new IOException("A block with more than one type of object");
            type = groupType;
        }
        if (type == null) throw new IOException("An empty block");
        return type;
    }

    private void findBorders(long firstBlock) throws IOException {
        borders[Type.RELATION.ordinal()] = border(Type.RELATION, firstBlock, fileSize);
        borders[Type.WAY.ordinal()] = border(Type.WAY, firstBlock, borders[Type.RELATION.ordinal()]);
        log.debug("Ways begin at {} MB, relations at {} MB of {}", borders[Type.WAY.ordinal()] / MB,
                borders[Type.RELATION.ordinal()] / MB, fileSize / MB);
    }

    /** Where the first block of this type or a later one begins, between two block starts (or the end). */
    private long border(Type type, long from, long to) throws IOException {
        if (from == to || !isBefore(from, type)) return from;
        long before = from, after = to;
        while (after - before > (long) WALK_CHUNKS * chunkBytes) {
            long candidate = nextBlob(before + (after - before) / 2, after);
            if (candidate == after) break;
            if (isBefore(candidate, type)) before = candidate; else after = candidate;
        }
        for (long next = blobAt(before).end(); next < after; next = blobAt(next).end()) {
            if (!isBefore(next, type)) return next;
        }
        return after;
    }

    private boolean isBefore(long blobStart, Type type) throws IOException {
        Blob blob = blobAt(blobStart);
        probe.read(read(blob.dataStart(), blob.dataBytes()), 0, blob.dataBytes());
        return typeOf(probe).compareTo(type) < 0;
    }

    /** The first block that starts at or after a place in the file, or the limit when none starts before it. */
    private long nextBlob(long from, long limit) throws IOException {
        for (long start = from; start < limit; start += chunkBytes) {
            // Windows overlap, so that a header across their border is found whole
            byte[] window = read(start, (int) Math.min(chunkBytes + DATA_HEADER.length + Integer.BYTES,
                    fileSize - start));
            for (int i = Integer.BYTES; i + DATA_HEADER.length <= window.length; i++) {
                if (window[i] != DATA_HEADER[0] || !startsWith(window, i, DATA_HEADER)) continue;
                long candidate = start + i - Integer.BYTES;
                if (candidate >= limit) return limit;
                if (isBlob(candidate)) return candidate;
            }
        }
        return limit;
    }

    /** Whether the bytes at this place are a block header: another one, or the file's end, must follow its block. */
    private boolean isBlob(long start) throws IOException {
        try {
            long next = blobAt(start).end();
            if (next != fileSize) blobAt(next);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private Blob blobAt(long start) throws IOException {
        return blobAt(start, OsmPbfEncoder.DATA_BLOB);
    }

    private Blob blobAt(long start, String type) throws IOException {
        byte[] head = read(start, (int) Math.min(MAX_HEADER_BYTES + Integer.BYTES, fileSize - start));
        Blob blob = blobAt(head, 0, head.length, start, type);
        if (blob == null) throw noBlock(start);
        return blob;
    }

    /** The header of a block of this type at an offset of the buffer, null when the buffer ends inside it. */
    private Blob blobAt(byte[] buffer, int offset, int length, long filePosition, String type)
            throws IOException {
        if (length - offset < Integer.BYTES) return null;
        int headerLength = ByteBuffer.wrap(buffer).getInt(offset);
        if (headerLength <= 0 || headerLength > MAX_HEADER_BYTES) throw noBlock(filePosition);
        if (length - offset - Integer.BYTES < headerLength) return null;
        int headerStart = offset + Integer.BYTES;
        ProtobufCursor header = new ProtobufCursor().at(buffer, headerStart, headerStart + headerLength);
        long dataSize = -1;
        boolean rightType = false;
        while (header.next()) {
            switch (header.field()) {
                case HEADER_TYPE -> rightType = type.equals(new String(header.bytes(), StandardCharsets.US_ASCII));
                case HEADER_DATA_SIZE -> dataSize = header.varint();
                default -> header.skip();
            }
        }
        if (!rightType) throw new IOException("No " + type + " block at " + filePosition);
        Blob blob = new Blob(filePosition, Integer.BYTES + headerLength, (int) dataSize);
        if (dataSize < 0 || dataSize > MAX_BLOB_BYTES || blob.end() > fileSize) throw noBlock(filePosition);
        return blob;
    }

    /** The blocks that lie whole in the first bytes of the buffer. */
    private List<Blob> blobsIn(byte[] buffer, long position, int length) throws IOException {
        List<Blob> blobs = new ArrayList<>();
        long next = position;
        while (next < position + length) {
            Blob blob = blobAt(buffer, (int) (next - position), length, next, OsmPbfEncoder.DATA_BLOB);
            if (blob == null || blob.end() > position + length) break;
            blobs.add(blob);
            next = blob.end();
        }
        return blobs;
    }

    private static IOException noBlock(long position) {
        return new IOException("No block of an .osm.pbf file at " + position);
    }

    private static boolean startsWith(byte[] bytes, int offset, byte[] prefix) {
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[offset + i] != prefix[i]) return false;
        }
        return true;
    }

    private byte[] read(long position, int length) throws IOException {
        byte[] bytes = new byte[length];
        read(position, bytes, length);
        return bytes;
    }

    private void read(long position, byte[] target, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(target, 0, length);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) {
                throw new IOException("The file ends at " + (position + buffer.position()));
            }
        }
    }
}
