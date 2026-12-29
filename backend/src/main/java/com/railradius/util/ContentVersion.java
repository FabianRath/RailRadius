package com.railradius.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * A version named by content: the first 8 bytes of the SHA-256 in hex, so equal bytes always get the same version and
 * changed bytes a new one. Names the browser data file (#9) and the browser engine (#12). Files are hashed here too,
 * for the headers, stamps and build infos that name their inputs by the whole SHA-256.
 */
public final class ContentVersion {

    private static final String HASH_ALGORITHM = "SHA-256";
    // 64 bits: a version names one of a handful of files, it doesn't have to resist forgery
    private static final int VERSION_BYTES = 8;
    // Large, so a hard disk that also feeds the parsing seeks less
    private static final int HASH_CHUNK_BYTES = 1 << 20;

    private ContentVersion() {
    }

    /** A digest to hash content with as it streams past; {@link #of(MessageDigest)} then names it. */
    public static MessageDigest digest() {
        try {
            return MessageDigest.getInstance(HASH_ALGORITHM);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JVM has " + HASH_ALGORITHM, e);
        }
    }

    /** The SHA-256 of the files' content, one after the other in the order given. */
    public static byte[] sha256(List<Path> files) throws IOException {
        MessageDigest digest = digest();
        byte[] chunk = new byte[HASH_CHUNK_BYTES];
        for (Path file : files) {
            try (InputStream in = Files.newInputStream(file)) {
                for (int read = in.read(chunk); read > 0; read = in.read(chunk)) digest.update(chunk, 0, read);
            }
        }
        return digest.digest();
    }

    public static String of(MessageDigest digest) {
        return HexFormat.of().formatHex(Arrays.copyOf(digest.digest(), VERSION_BYTES));
    }

    public static String of(byte[] content) {
        MessageDigest digest = digest();
        digest.update(content);
        return of(digest);
    }
}
