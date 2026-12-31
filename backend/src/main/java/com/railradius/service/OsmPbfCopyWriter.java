package com.railradius.service;

import com.railradius.service.OsmObjects.Node;
import com.railradius.service.OsmObjects.Relation;
import com.railradius.service.OsmObjects.Way;
import com.railradius.service.OsmPbfFormat.HeaderBlock;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Writes a sorted .osm.pbf file whose relations and ways arrive before its nodes: their compressed blocks (250 MB for
 * the planet's rail) wait in memory until the nodes are written.
 */
final class OsmPbfCopyWriter implements Closeable {

    private static final String WRITING_PROGRAM = "RailRadius OsmExtractFilter";
    private static final int WRITE_BUFFER_BYTES = 8 << 20;

    private final OutputStream out;
    private final BlockQueue<Node> nodes;
    // Gigabytes for the base map's water (#479), so they wait in a file of their own
    private final Path wayFile;
    private final OutputStream wayBlobs;
    private final List<byte[]> relationBlobs = new ArrayList<>();
    private final BlockQueue<Way> ways;
    private final BlockQueue<Relation> relations;

    /** Objects of one type on their way into blocks, compressed on the common pool and handed on in order. */
    private static final class BlockQueue<T> {
        private final Function<List<T>, byte[]> encoder;
        private final Consumer<byte[]> sink;
        private final Deque<CompletableFuture<byte[]>> inFlight = new ArrayDeque<>();
        private List<T> block = new ArrayList<>();

        BlockQueue(Function<List<T>, byte[]> encoder, Consumer<byte[]> sink) {
            this.encoder = encoder;
            this.sink = sink;
        }

        void add(List<T> objects) {
            for (T object : objects) {
                block.add(object);
                if (block.size() == OsmPbfEncoder.OBJECTS_PER_BLOCK) submit();
            }
            while (!inFlight.isEmpty()
                    && (inFlight.getFirst().isDone() || inFlight.size() > OsmPbfSections.MAX_IN_FLIGHT)) {
                handOn();
            }
        }

        void finish() {
            if (!block.isEmpty()) submit();
            while (!inFlight.isEmpty()) handOn();
        }

        private void submit() {
            List<T> full = block;
            inFlight.addLast(CompletableFuture.supplyAsync(() -> encoder.apply(full)));
            block = new ArrayList<>(OsmPbfEncoder.OBJECTS_PER_BLOCK);
        }

        private void handOn() {
            sink.accept(inFlight.removeFirst().join());
        }
    }

    /** Takes over the source's header but for the program that wrote it. */
    OsmPbfCopyWriter(Path file, byte[] sourceHeaderBlob) throws IOException {
        byte[] header = OsmPbfEncoder.blob(OsmPbfFormat.HEADER_BLOB, header(sourceHeaderBlob));
        out = new BufferedOutputStream(Files.newOutputStream(file), WRITE_BUFFER_BYTES);
        out.write(header);
        wayFile = Path.of(file + ".ways.part");
        wayBlobs = new BufferedOutputStream(Files.newOutputStream(wayFile), WRITE_BUFFER_BYTES);
        nodes = new BlockQueue<>(OsmPbfEncoder::nodes, blob -> write(out, blob));
        ways = new BlockQueue<>(OsmPbfEncoder::ways, blob -> write(wayBlobs, blob));
        relations = new BlockQueue<>(OsmPbfEncoder::relations, relationBlobs::add);
    }

    void relations(List<Relation> next) {
        relations.add(next);
    }

    void ways(List<Way> next) {
        ways.add(next);
    }

    void nodes(List<Node> next) {
        nodes.add(next);
    }

    /** Writes what is left, in the order of a sorted file. */
    void finish() throws IOException {
        nodes.finish();
        ways.finish();
        relations.finish();
        wayBlobs.close();
        Files.copy(wayFile, out);
        relationBlobs.forEach(blob -> write(out, blob));
    }

    @Override
    public void close() throws IOException {
        try (out; wayBlobs) {
            Files.deleteIfExists(wayFile);
        }
    }

    private static void write(OutputStream out, byte[] blob) {
        try {
            out.write(blob);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] header(byte[] sourceBlob) throws IOException {
        ProtobufCursor source = new ProtobufCursor(OsmPbfBlock.inflated(sourceBlob));
        ProtobufWriter header = new ProtobufWriter(), replication = new ProtobufWriter();
        while (source.next()) {
            switch (source.field()) {
                case HeaderBlock.BOX -> header.bytesField(HeaderBlock.BOX, source.bytes());
                case HeaderBlock.REQUIRED -> {
                    String feature = new String(source.bytes(), StandardCharsets.UTF_8);
                    if (!OsmPbfFormat.REQUIRED_FEATURES.contains(feature)) {
                        throw new IOException("The file needs a feature this program does not know: " + feature);
                    }
                }
                case HeaderBlock.TIMESTAMP, HeaderBlock.SEQUENCE ->
                        replication.varintField(source.field(), source.varint());
                case HeaderBlock.URL -> replication.bytesField(HeaderBlock.URL, source.bytes());
                default -> source.skip();
            }
        }
        for (String feature : OsmPbfFormat.REQUIRED_FEATURES) {
            header.bytesField(HeaderBlock.REQUIRED, feature.getBytes(StandardCharsets.UTF_8));
        }
        header.bytesField(HeaderBlock.OPTIONAL, OsmPbfFormat.SORTED.getBytes(StandardCharsets.UTF_8));
        header.bytesField(HeaderBlock.PROGRAM, WRITING_PROGRAM.getBytes(StandardCharsets.UTF_8));
        header.append(replication);
        return header.toBytes();
    }
}
