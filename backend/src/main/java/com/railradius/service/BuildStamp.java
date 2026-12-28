package com.railradius.service;

import com.railradius.util.ContentVersion;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * What a build tool's files were made from, kept next to the first of them ({@code <file>.stamp}), so the tool is
 * skipped when nothing it reads has changed: a line for the code ({@link CodeVersion}), one per value and per file it
 * reads, and one per file it wrote, so a file that was replaced or removed since is built again. Files count by their
 * content's hash. With the size and time of the last look a file is not hashed again: reading the planet's rail copy
 * from a hard disk would take longer than all that is left to do when nothing has changed.
 */
@Slf4j
final class BuildStamp {

    private static final String SUFFIX = ".stamp";
    private static final String PART_SUFFIX = ".part";
    private static final String SEPARATOR = "\t";
    private static final int BUFFER_BYTES = 1 << 20;

    private final List<String> values = new ArrayList<>();
    private final List<Path> inputs = new ArrayList<>();
    // The inputs as they were before the tool read them, and hashes by such a state from the stamp there was
    private final List<String> inputStates = new ArrayList<>();
    private final Map<String, String> hashes = new HashMap<>();

    /** The stamp of a tool that is about to run; its code is the first thing it depends on. */
    static BuildStamp of(Class<?> tool) throws IOException {
        return new BuildStamp().value(tool.getSimpleName(), CodeVersion.of(tool));
    }

    BuildStamp value(String name, Object value) {
        values.add(name + SEPARATOR + value);
        return this;
    }

    BuildStamp files(List<Path> files) throws IOException {
        for (Path file : files) {
            inputs.add(file);
            inputStates.add(state(file));
        }
        return this;
    }

    /** Whether the files were written from these inputs, are still as they were written and not out of date. */
    boolean isOf(List<Path> files, LocalDate today) throws IOException {
        Path stampFile = fileOf(files.getFirst());
        if (!Files.isRegularFile(stampFile)) return false;
        for (Path file : files) {
            if (!Files.isRegularFile(file)) return false;
        }
        List<String> stamped = Files.readAllLines(stampFile);
        LocalDate validUntil = LocalDate.parse(stamped.getFirst());
        for (String line : stamped) {
            int hash = line.lastIndexOf(SEPARATOR);
            if (hash >= 0) hashes.put(line.substring(0, hash), line.substring(hash + 1));
        }
        List<String> now = lines(validUntil, files);
        List<String> contentBefore = stamped.stream().map(BuildStamp::withoutState).toList();
        List<String> content = now.stream().map(BuildStamp::withoutState).toList();
        if (today.isAfter(validUntil) || !content.equals(contentBefore)) {
            log.info("{} is built again: valid until {}, changed {}", files.getFirst(), validUntil,
                    content.stream().filter(line -> !contentBefore.contains(line)).toList());
            return false;
        }
        // The same content with another time: not to be hashed again next time
        if (!now.equals(stamped)) write(stampFile, now);
        return true;
    }

    /** Records that the files were just written from these inputs. */
    void write(List<Path> files, LocalDate validUntil) throws IOException {
        write(fileOf(files.getFirst()), lines(validUntil, files));
    }

    private static void write(Path stampFile, List<String> lines) throws IOException {
        Path part = stampFile.resolveSibling(stampFile.getFileName() + PART_SUFFIX);
        Files.write(part, lines);
        Files.move(part, stampFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static Path fileOf(Path file) {
        return file.resolveSibling(file.getFileName() + SUFFIX);
    }

    private List<String> lines(LocalDate validUntil, List<Path> outputs) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add(validUntil.toString());
        lines.addAll(values);
        for (int i = 0; i < inputs.size(); i++) lines.add(line(inputs.get(i), inputStates.get(i)));
        for (Path file : outputs) lines.add(line(file, state(file)));
        return lines;
    }

    /** The file's state and hash; throws if it is no longer in that state. */
    private String line(Path file, String state) throws IOException {
        String hash = hashes.get(state);
        if (hash == null) {
            hash = hash(file);
            hashes.put(state, hash);
        }
        if (!state.equals(state(file))) throw new IOException(file + " changed while it was read");
        return state + SEPARATOR + hash;
    }

    private static String state(Path file) throws IOException {
        return "file" + SEPARATOR + file.getFileName() + SEPARATOR + Files.size(file) + SEPARATOR
                + Files.getLastModifiedTime(file).toInstant();
    }

    /** A file's line by name and hash only; other lines as they are. */
    private static String withoutState(String line) {
        String[] parts = line.split(SEPARATOR);
        return parts.length == 5 ? parts[1] + SEPARATOR + parts[4] : line;
    }

    private static String hash(Path file) throws IOException {
        MessageDigest digest = ContentVersion.digest();
        byte[] buffer = new byte[BUFFER_BYTES];
        try (InputStream in = Files.newInputStream(file)) {
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
