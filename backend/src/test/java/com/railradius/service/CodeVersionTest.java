package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

class CodeVersionTest {

    @TempDir
    Path tempDir;

    @Test
    void everyClassAndResourceTheToolReachesIsFoundWithoutAList() throws IOException {
        Set<String> files = new TreeSet<>();
        Set<String> jars = new TreeSet<>();

        CodeVersion.collect(StationNameSources.class, files, jars);

        assertThat(files).contains("com/railradius/service/StationNameSources.class",
                "com/railradius/service/StationNameSources$NamedNode.class",
                "com/railradius/service/OsmPbfReader$TaggedNodeVisitor.class",
                "com/railradius/service/WikipediaTitles.class", "com/railradius/service/Romanization.class");
        assertThat(files).doesNotContain("com/railradius/service/TrackNetworkExtract.class");
        assertThat(jars).anyMatch(jar -> jar.startsWith("jackson-databind"));
    }

    @Test
    void aChangeInAHelperOfTheToolIsAnotherVersionAndOneElsewhereIsNot() throws Exception {
        String version = versionAfterAChangeIn(null);

        assertThat(versionAfterAChangeIn("OsmPbfReader")).isNotEqualTo(version);
        assertThat(versionAfterAChangeIn("StationNameSources")).isEqualTo(version);
    }

    /** The track tool's version when loaded from a copy of our classes in which a string of this class is another. */
    private String versionAfterAChangeIn(String changedClass) throws Exception {
        Path classes = Files.createTempDirectory(tempDir, "classes");
        Path service = Files.createDirectories(classes.resolve("com/railradius/service"));
        Files.createDirectories(classes.resolve("com/railradius/util"));
        Path ours = Path.of(BuildStamp.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        for (String folder : new String[] {"service", "util"}) {
            try (var files = Files.newDirectoryStream(ours.resolve("com/railradius").resolve(folder), "*.class")) {
                for (Path file : files) {
                    Files.copy(file, classes.resolve("com/railradius").resolve(folder).resolve(file.getFileName()));
                }
            }
        }
        if (changedClass != null) {
            Path file = service.resolve(changedClass + ".class");
            String bytes = Files.readString(file, StandardCharsets.ISO_8859_1);
            Files.writeString(file, bytes.replace("LineNumberTable", "LineNumberTabla"), StandardCharsets.ISO_8859_1);
        }
        try (URLClassLoader loader = new URLClassLoader(new URL[] {classes.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            return CodeVersion.of(loader.loadClass(TrackNetworkExtract.class.getName()));
        }
    }
}
