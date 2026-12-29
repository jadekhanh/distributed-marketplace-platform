package com.jade.catalogservice.config;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * S3 configuration to create AWS S3 client to be used by application
 * S3 stores product images and other uploaded marketplace files
 */
@Configuration
public class S3Config {

    // reads AWS region from application.yml
    @Value("${aws.region}")
    private String awsRegion;

    // signing is local and uses the same default credential chain as the client
    @Bean
    public S3Presigner s3Presigner() {
        return S3Presigner.builder().region(Region.of(awsRegion)).build();
    }

    // creates an S3 client bean that other services can inject and use
    @Bean
    public S3Client s3Client() {
        return S3Client.builder()
                .region(Region.of(awsRegion))
                // bounded: the SDK has no overall timeout of its own. PutObject is safe to retry (same key).
                .overrideConfiguration(o -> o
                        .apiCallAttemptTimeout(Duration.ofSeconds(10))
                        .apiCallTimeout(Duration.ofSeconds(30)))
                .build();
    }
}