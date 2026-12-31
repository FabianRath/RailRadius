package com.railradius.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

class ProfileFoldersTest {

    @ParameterizedTest
    @ValueSource(strings = {"railradius.browser-data.directory", "railradius.landscape.directory",
            "railradius.map-names.directory"})
    void eachProfileWritesItsBuiltFilesToAFolderOfItsOwn(String key) {
        // BrowserDataStore, LandscapeStore and MapNamesStore delete every file of their folder they didn't just write, so a shared
        // folder loses the other profile's files on each start (#335)
        List<String> directories = Stream.of("application.yml", "application-dev.yml", "application-mini.yml")
                .map(file -> property(file, key))
                .toList();

        assertThat(directories).doesNotContainNull().doesNotHaveDuplicates();
    }

    @ParameterizedTest
    @ValueSource(strings = {"railradius.usage.file", "railradius.usage.start-file", "railradius.graph.layout-file"})
    void eachProfileHasDataFilesOfItsOwn(String key) {
        // Test searches stay out of the real counts, and the full data's picture away from the small profiles'
        List<String> files = Stream.of("application.yml", "application-dev.yml", "application-mini.yml")
                .map(file -> property(file, key))
                .toList();

        assertThat(files).doesNotContainNull().doesNotHaveDuplicates();
    }

    private static String property(String file, String key) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(file));
        Properties properties = yaml.getObject();
        return properties == null ? null : properties.getProperty(key);
    }
}
