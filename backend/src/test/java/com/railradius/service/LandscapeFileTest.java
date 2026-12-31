package com.railradius.service;

import com.railradius.service.LandscapeField.Grid;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

class LandscapeFileTest {

    // The page's decoder reads the same recording (frontend/test/landscape-page-rules.test.js)
    @Test
    void heightsAreWrittenAsThePageDecodesThem() throws IOException {
        JsonNode sample;
        try (InputStream in = getClass().getResourceAsStream("/landscape-heights-sample.json")) {
            sample = new ObjectMapper().readTree(in);
        }
        JsonNode grid = sample.get("grid");
        float[] values = new float[sample.get("values").size()];
        for (int i = 0; i < values.length; i++) values[i] = sample.get("values").get(i).floatValue();

        ByteArrayOutputStream written = new ByteArrayOutputStream();
        LandscapeFile.writeHeights(written, new LandscapeFile.Heights(new Grid(grid.get("left").asDouble(),
                grid.get("top").asDouble(), grid.get("cell").asDouble(), grid.get("width").asInt(),
                grid.get("height").asInt(), grid.get("cellKm").asDouble()), values), sample.get("busiest").asDouble());

        assertThat(Base64.getEncoder().encodeToString(written.toByteArray())).isEqualTo(sample.get("file").asString());
    }
}
