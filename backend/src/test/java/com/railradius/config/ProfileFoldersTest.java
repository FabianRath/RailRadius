package com.railradius.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

class ProfileFoldersTest {

    private static final String BROWSER_DATA_DIRECTORY = "railradius.browser-data.directory";

    @Test
    void eachProfileWritesItsBrowserFilesToAFolderOfItsOwn() {
        // BrowserDataStore deletes every file of its folder it didn't just write, so a shared folder loses the
        // other profile's files on each start (#335)
        List<String> directories = Stream.of(
                property("application.yml", BROWSER_DATA_DIRECTORY),
                property("application-dev.yml", BROWSER_DATA_DIRECTORY),
                property("application-mini.yml", BROWSER_DATA_DIRECTORY)).toList();

        assertThat(directories).doesNotContainNull().doesNotHaveDuplicates();
    }

    @ParameterizedTest
    @ValueSource(strings = {"railradius.usage.file", "railradius.usage.start-file"})
    void testSearchesOfTheLocalProfilesStayOutOfTheRealCounts(String key) {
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
