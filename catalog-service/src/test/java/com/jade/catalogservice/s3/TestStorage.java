package com.jade.catalogservice.s3;

import static org.mockito.Mockito.mock;

import java.time.Duration;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** An S3Service over a mocked client and a real presigner with made-up credentials. Signing never leaves the JVM. */
public final class TestStorage {

    public static final String BUCKET = "synthetic-test-bucket";

    private TestStorage() {
    }

    public static S3Service service(S3Client client) {
        return service(client, temporaryCredentials(), "deployment/products/", Duration.ofMinutes(10));
    }

    public static S3Service service() {
        return service(mock(S3Client.class));
    }

    static AwsCredentialsProvider temporaryCredentials() {
        return StaticCredentialsProvider.create(
                AwsSessionCredentials.create("SYNTHETICKEYID", "synthetic-secret", "synthetic-session-token"));
    }

    static S3Service service(S3Client client, AwsCredentialsProvider credentials, String prefix, Duration ttl) {
        S3Presigner presigner = S3Presigner.builder().region(Region.US_EAST_2).credentialsProvider(credentials).build();
        return new S3Service(client, presigner, BUCKET, "us-east-2", prefix, ttl);
    }
}
