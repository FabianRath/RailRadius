package com.railradius.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Stands in for the brotli tool in {@link BrotliToolTest}: its first argument says whether it copies its input to the
 * output, fails after writing half of it, or hangs; the others are the tool's.
 */
public final class FakeBrotli {

    private static final String OUTPUT = "--output=";

    private FakeBrotli() {
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        Path output = null;
        for (String argument : args) {
            if (argument.startsWith(OUTPUT)) output = Path.of(argument.substring(OUTPUT.length()));
        }
        byte[] input = Files.readAllBytes(Path.of(args[args.length - 1]));
        switch (args[0]) {
            case "copy" -> Files.write(output, input);
            case "fail" -> {
                Files.write(output, new byte[] {input[0]});
                System.exit(1);
            }
            default -> Thread.sleep(Long.MAX_VALUE);
        }
    }
}
