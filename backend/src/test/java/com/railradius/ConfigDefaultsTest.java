package com.railradius;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Every setting has its default twice, in its {@code @Value} and in application.yml: the two must agree. */
class ConfigDefaultsTest {

    private static final Pattern VALUE =
            Pattern.compile("@Value\\(\"\\$\\{(railradius\\.[^:}]+):([^}]+)}\"\\)");
    // ${ENVIRONMENT_VARIABLE:default}
    private static final Pattern OVERRIDABLE = Pattern.compile("\\$\\{[A-Z_]+:(.*)}");

    @Test
    void theDefaultsInTheCodeAreThoseOfApplicationYml() throws IOException {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        // Of the main resources: no test file of this name hides it
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties configured = yaml.getObject();
        List<String> annotated;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            annotated = files.filter(file -> file.toString().endsWith(".java")).map(ConfigDefaultsTest::read).toList();
        }

        List<MatchResult> defaults = annotated.stream().flatMap(source -> VALUE.matcher(source).results()).toList();

        assertThat(defaults).isNotEmpty().allSatisfy(value -> assertThat(OVERRIDABLE
                .matcher(String.valueOf(configured.get(value.group(1)))).replaceFirst("$1"))
                .as(value.group(1))
                .isEqualTo(value.group(2)));
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
