package com.railradius.service;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * One build at a time of a file that several runs may write, whatever checkout or work folder they start from: a lock
 * of the operating system on {@code <file>.lock} next to it, which it frees when the process ends and not before. The
 * scripts' own locks (scripts/lib/work-lock.sh) go when their script does, and a Java process may outlive it.
 */
@Slf4j
final class BuildLock {

    private static final String SUFFIX = ".lock";

    private BuildLock() {
    }

    /** Waits until no other process holds the file, which is held until the channel is closed. */
    static FileChannel hold(Path file) throws IOException {
        Path lockFile = file.resolveSibling(file.getFileName() + SUFFIX).toAbsolutePath();
        Files.createDirectories(lockFile.getParent());
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        if (channel.tryLock() == null) {
            log.info("Waiting for another build of {}", file);
            channel.lock();
        }
        return channel;
    }
}
