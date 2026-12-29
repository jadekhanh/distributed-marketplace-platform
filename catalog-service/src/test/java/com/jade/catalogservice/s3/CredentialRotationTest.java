package com.jade.catalogservice.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import com.jade.catalogservice.config.S3Config;

import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

/**
 * On the deployment host, temporary credentials are renewed by replacing the shared credentials file
 * (deploy/aws). The running service must use the new ones without a restart. Synthetic values; nothing is sent.
 */
class CredentialRotationTest {

    private static final String[] PROPERTIES = { "aws.sharedCredentialsFile", "aws.configFile", "aws.profile" };

    @AfterEach
    void restore() {
        for (String property : PROPERTIES) {
            System.clearProperty(property);
        }
    }

    /** What the host's refresh script does: write beside the file, then rename over it. */
    private static void replace(Path file, String generation) throws IOException {
        Path next = file.resolveSibling(".credentials.next");
        Files.writeString(next, "[default]\naws_access_key_id = SYNTHETIC" + generation
                + "\naws_secret_access_key = synthetic-secret-" + generation
                + "\naws_session_token = synthetic-token-" + generation + "\n");
        Files.move(next, file, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String sign(S3Presigner presigner) {
        return presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(10))
                .getObjectRequest(GetObjectRequest.builder().bucket("synthetic-bucket").key("deployment/products/1/a").build())
                .build()).url().toExternalForm();
    }

    @Test
    void aReplacedCredentialsFileIsUsedWithoutARestart(@TempDir Path directory) throws Exception {
        // environment credentials would take precedence over the file
        assumeTrue(System.getenv("AWS_ACCESS_KEY_ID") == null);
        Path file = directory.resolve("credentials");
        replace(file, "ONE");
        System.setProperty("aws.sharedCredentialsFile", file.toString());
        System.setProperty("aws.configFile", Files.createFile(directory.resolve("config")).toString());
        System.setProperty("aws.profile", "default");

        S3Config config = new S3Config();
        ReflectionTestUtils.setField(config, "awsRegion", "us-east-2");
        try (S3Presigner presigner = config.s3Presigner()) {
            assertThat(sign(presigner)).contains("SYNTHETICONE", "synthetic-token-ONE");

            Thread.sleep(1100); // the SDK looks at the file's modification time, at most once a second
            replace(file, "TWO");
            Thread.sleep(1100);

            assertThat(sign(presigner)).contains("SYNTHETICTWO", "synthetic-token-TWO")
                    .doesNotContain("synthetic-token-ONE");
        }
    }
}
