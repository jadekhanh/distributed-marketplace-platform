package com.jade.catalogservice.s3;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/** The image the demonstration uploads (scripts/deploy/demo.py) must pass the production validator. */
class DemoImageFixtureTest {

    @Test
    void theDemonstrationImageIsAccepted() throws IOException {
        String source = Files.readString(Path.of("..", "scripts", "deploy", "demo.py"));
        var assignment = Pattern.compile("(?s)\\nPNG = bytes\\.fromhex\\((.*?)\\)\\n").matcher(source);
        assertThat(assignment.find()).isTrue();
        var hex = new StringBuilder();
        var literal = Pattern.compile("\"([0-9a-f]+)\"").matcher(assignment.group(1));
        while (literal.find()) {
            hex.append(literal.group(1));
        }
        byte[] image = HexFormat.of().parseHex(hex);

        var validator = new ProductImageValidator(5_242_880, 12_000_000, 8000);
        assertThat(validator.validate(image, "image/png")).isEqualTo(ProductImageType.PNG);
    }
}
