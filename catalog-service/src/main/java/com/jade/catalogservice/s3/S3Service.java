package com.jade.catalogservice.s3;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.jade.catalogservice.product.ProductImage;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

/**
 * The private product-image bucket. Uploads go under {@code <prefix><productId>/}; reading them needs a
 * short-lived presigned URL, which is created per response and never stored, cached or logged.
 *
 * Only an object key that this application generated for the image's own product is ever signed. Nothing is
 * signed, and nothing is fetched, on the strength of a URL a seller supplied.
 */
@Service
public class S3Service {

    private static final Logger log = LoggerFactory.getLogger(S3Service.class);
    private static final Duration MIN_TTL = Duration.ofMinutes(1);
    private static final Duration MAX_TTL = Duration.ofHours(1);
    private static final Pattern PREFIX = Pattern.compile("(?:[a-z0-9][a-z0-9_-]*/)+");
    private static final String OBJECT_NAME = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(?:jpg|png)";
    private static final Pattern SIGNED = Pattern.compile("(?i)[?&](x-amz-(signature|credential|security-token)|awsaccesskeyid)=");

    private final S3Client s3client;
    private final S3Presigner presigner;
    private final String bucket;
    private final String region;
    private final String keyPrefix;
    private final Duration urlTtl;

    public S3Service(S3Client s3client, S3Presigner presigner,
            @Value("${aws.s3.bucket}") String bucket,
            @Value("${aws.region}") String region,
            @Value("${aws.s3.key-prefix:deployment/products/}") String keyPrefix,
            @Value("${aws.s3.presigned-url-ttl:PT10M}") Duration urlTtl) {
        if (!PREFIX.matcher(keyPrefix).matches()) {
            throw new IllegalStateException("aws.s3.key-prefix must be lowercase path segments ending in '/'");
        }
        if (urlTtl.compareTo(MIN_TTL) < 0 || urlTtl.compareTo(MAX_TTL) > 0) {
            throw new IllegalStateException("aws.s3.presigned-url-ttl must be between 1 minute and 1 hour");
        }
        this.s3client = s3client;
        this.presigner = presigner;
        this.bucket = bucket;
        this.region = region;
        this.keyPrefix = keyPrefix;
        this.urlTtl = urlTtl;
    }

    public void uploadBytes(String key, byte[] fileBytes, String contentType) {
        PutObjectRequest request = PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType).build();
        s3client.putObject(request, software.amazon.awssdk.core.sync.RequestBody.fromBytes(fileBytes));
    }

    /** The stable, unsigned address of an object. It grants nothing: the bucket is private. */
    public String buildObjectUrl(String key) {
        return "https://" + bucket + ".s3." + region + ".amazonaws.com/" + key;
    }

    /** Server-chosen parts only: nothing from the client's file name is used. */
    public String buildProductImageKey(Long productId, ProductImageType type) {
        return keyPrefix + productId + "/" + UUID.randomUUID() + "." + type.extension();
    }

    /** Whether the key is one {@link #buildProductImageKey} could have produced for this product. */
    public boolean isProductImageKey(Long productId, String key) {
        return productId != null && key != null
                && key.matches(Pattern.quote(keyPrefix + productId + "/") + OBJECT_NAME);
    }

    /** A URL a seller may not submit: an already signed one, or one naming the application's own objects. */
    public boolean isRefusedExternalUrl(String url) {
        if (SIGNED.matcher(url).find()) {
            return true;
        }
        String decoded = url;
        try {
            decoded = URLDecoder.decode(url, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            // not percent-encoded: check it as written
        }
        String lower = decoded.toLowerCase(Locale.ROOT);
        return lower.contains(bucket.toLowerCase(Locale.ROOT)) && lower.contains("/" + keyPrefix);
    }

    /**
     * What a client should use to fetch the image: a presigned GET for an application-managed object, otherwise
     * the stored URL. The URL stops working after the configured time, or earlier if the signing credentials expire.
     */
    public String viewUrl(ProductImage image) {
        String key = image.getObjectKey();
        if (key == null || image.getProduct() == null || !isProductImageKey(image.getProduct().getId(), key)) {
            return image.getUrl();
        }
        try {
            return presigner.presignGetObject(GetObjectPresignRequest.builder()
                    .signatureDuration(urlTtl)
                    .getObjectRequest(GetObjectRequest.builder().bucket(bucket).key(key).build())
                    .build()).url().toExternalForm();
        } catch (SdkException e) {
            // the catalog stays readable; the image does not load until signing works again
            log.warn("Could not sign product image {}: {}", image.getId(), e.getClass().getSimpleName());
            return image.getUrl();
        }
    }
}
