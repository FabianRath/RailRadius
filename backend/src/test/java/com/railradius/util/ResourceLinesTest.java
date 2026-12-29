package com.railradius.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ResourceLinesTest {

    @TempDir
    Path tempDir;

    @Test
    void aByteOrderMarkDoesNotHideTheCommentInTheFirstLine() throws IOException {
        Path file = Files.writeString(tempDir.resolve("list.txt"), "\uFEFF# comment\nline\n");

        assertThat(ResourceLines.read(file)).containsExactly("line");
    }
}
