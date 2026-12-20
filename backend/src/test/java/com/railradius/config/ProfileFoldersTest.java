package com.railradius.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

class ProfileFoldersTest {

    private static final String BROWSER_DATA_DIRECTORY = "railradius.browser-data.directory";

    @Test
    void eachProfileWritesItsBrowserFilesToAFolderOfItsOwn() {
        // BrowserDataStore deletes every file of its folder it didn't just write, so a shared folder loses the
        // other profile's files on each start (#335)
        List<String> directories = Stream.of(
                browserDataDirectory("application.yml"),
                browserDataDirectory("application-dev.yml"),
                browserDataDirectory("application-mini.yml")).toList();

        assertThat(directories).doesNotContainNull().doesNotHaveDuplicates();
    }

    private static String browserDataDirectory(String file) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(file));
        Properties properties = yaml.getObject();
        return properties == null ? null : properties.getProperty(BROWSER_DATA_DIRECTORY);
    }
}
