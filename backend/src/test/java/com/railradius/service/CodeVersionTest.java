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
        Path classes = copyOfOurClasses();
        String version = trackToolVersion(classes);

        assertThat(versionWithChanged(classes, "OsmPbfReader")).isNotEqualTo(version);
        assertThat(versionWithChanged(classes, "StationNameSources")).isEqualTo(version);
    }

    private Path copyOfOurClasses() throws Exception {
        Path classes = tempDir.resolve("classes");
        Path ours = Path.of(BuildStamp.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        for (String folder : new String[] {"com/railradius/service", "com/railradius/util"}) {
            Files.createDirectories(classes.resolve(folder));
            try (var files = Files.newDirectoryStream(ours.resolve(folder), "*.class")) {
                for (Path file : files) {
                    Files.copy(file, classes.resolve(folder).resolve(file.getFileName()));
                }
            }
        }
        return classes;
    }

    /** The track tool's version with a string of this class of the copy another, which is put back afterwards. */
    private static String versionWithChanged(Path classes, String changedClass) throws Exception {
        Path file = classes.resolve("com/railradius/service").resolve(changedClass + ".class");
        byte[] original = Files.readAllBytes(file);
        String bytes = new String(original, StandardCharsets.ISO_8859_1);
        Files.writeString(file, bytes.replace("LineNumberTable", "LineNumberTabla"), StandardCharsets.ISO_8859_1);
        String version = trackToolVersion(classes);
        Files.write(file, original);
        return version;
    }

    /** The track tool's version when loaded from these classes. */
    private static String trackToolVersion(Path classes) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new URL[] {classes.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            return CodeVersion.of(loader.loadClass(TrackNetworkExtract.class.getName()));
        }
    }
}
