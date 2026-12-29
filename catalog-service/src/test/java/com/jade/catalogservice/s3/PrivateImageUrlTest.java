package com.jade.catalogservice.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.math.BigDecimal;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.product.Product;
import com.jade.catalogservice.product.ProductImage;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;

/** Object keys and presigned URLs. Synthetic credentials; nothing is sent anywhere. */
@ExtendWith(OutputCaptureExtension.class)
class PrivateImageUrlTest {

    private final S3Service storage = TestStorage.service();

    private static Product product(long id) {
        Product p = new Product(5L, "Synthetic", "synthetic", new Category("c", "d"), BigDecimal.ONE, 1);
        p.setId(id);
        return p;
    }

    private ProductImage managed(Product product, String key) {
        ProductImage image = ProductImage.managed(product, storage.buildObjectUrl(key), key);
        product.addImage(image);
        return image;
    }

    @Test
    void keysAreRandomAndUnderTheProductsOwnPrefix() {
        String first = storage.buildProductImageKey(10L, ProductImageType.PNG);
        String second = storage.buildProductImageKey(10L, ProductImageType.PNG);

        assertThat(first).matches("deployment/products/10/[0-9a-f-]{36}\\.png").isNotEqualTo(second);
        assertThat(storage.isProductImageKey(10L, first)).isTrue();
        assertThat(storage.isProductImageKey(1L, first)).isFalse();
        assertThat(storage.isProductImageKey(100L, first)).isFalse();
    }

    @Test
    void aManagedImageGetsATemporaryUrlForTenMinutes() {
        ProductImage image = managed(product(10L), storage.buildProductImageKey(10L, ProductImageType.JPEG));

        String url = storage.viewUrl(image);

        assertThat(url).startsWith("https://" + TestStorage.BUCKET + ".s3.us-east-2.amazonaws.com/deployment/products/10/")
                .contains("X-Amz-Expires=600", "X-Amz-Signature=", "X-Amz-Security-Token=")
                .doesNotContain("synthetic-secret");
        assertThat(image.getUrl()).doesNotContain("?"); // what is stored stays unsigned
    }

    @Test
    void eachReadSignsAgainSoAnExpiredUrlIsReplaced() throws InterruptedException {
        ProductImage image = managed(product(10L), storage.buildProductImageKey(10L, ProductImageType.PNG));
        String first = storage.viewUrl(image);
        Thread.sleep(1100); // signatures are dated to the second

        assertThat(storage.viewUrl(image)).isNotEqualTo(first);
    }

    @Test
    void onlyKeysGeneratedForThatProductAreSigned() {
        Product mine = product(10L);
        String someoneElses = storage.buildProductImageKey(11L, ProductImageType.PNG);

        for (String key : new String[] { someoneElses, "deployment/products/10/../11/a.png", "private/report.pdf",
                "products/10/00000000-0000-0000-0000-000000000000.png", "" }) {
            ProductImage image = ProductImage.managed(mine, "https://example.test/x.png", key);
            assertThat(storage.viewUrl(image)).as(key).isEqualTo("https://example.test/x.png");
        }
    }

    @Test
    void externalAndHistoricalUrlsAreReturnedAsStored() {
        for (String url : new String[] { "https://images.example.test/bunny.png",
                storage.buildObjectUrl("products/10/old-upload.png") }) {
            assertThat(storage.viewUrl(new ProductImage(product(10L), url))).isEqualTo(url);
        }
    }

    @Test
    void signedUrlsAndTheApplicationsOwnObjectsAreNotAcceptedAsExternalUrls() {
        String key = storage.buildProductImageKey(11L, ProductImageType.PNG);

        assertThat(storage.isRefusedExternalUrl(storage.buildObjectUrl(key))).isTrue();
        assertThat(storage.isRefusedExternalUrl("https://s3.us-east-2.amazonaws.com/" + TestStorage.BUCKET + "/" + key)).isTrue();
        assertThat(storage.isRefusedExternalUrl(storage.buildObjectUrl(key).replace("products/", "products%2F"))).isTrue();
        assertThat(storage.isRefusedExternalUrl("https://other.example/a.png?X-Amz-Signature=abc")).isTrue();
        assertThat(storage.isRefusedExternalUrl("https://other.example/a.png?x-amz-credential=abc")).isTrue();
        assertThat(storage.isRefusedExternalUrl("https://images.example.test/a.png?width=200")).isFalse();
    }

    @Test
    void aSigningFailureLeavesTheCatalogReadableAndLogsNoDetail(CapturedOutput output) {
        AwsCredentialsProvider expired = () -> {
            throw SdkClientException.create("synthetic-provider-detail");
        };
        S3Service failing = TestStorage.service(mock(S3Client.class), expired, "deployment/products/", Duration.ofMinutes(10));
        ProductImage image = managed(product(10L), failing.buildProductImageKey(10L, ProductImageType.PNG));

        assertThat(failing.viewUrl(image)).isEqualTo(image.getUrl());
        assertThat(output).contains("SdkClientException").doesNotContain("synthetic-provider-detail", "X-Amz-");
    }

    @Test
    void prefixAndLifetimeAreConfigurableWithinBounds() {
        var credentials = TestStorage.temporaryCredentials();
        S3Service custom = TestStorage.service(mock(S3Client.class), credentials, "staging/img/", Duration.ofMinutes(1));
        Product p = product(10L);
        ProductImage image = ProductImage.managed(p, "u", custom.buildProductImageKey(10L, ProductImageType.PNG));

        assertThat(custom.viewUrl(image)).contains("/staging/img/10/", "X-Amz-Expires=60&");
        for (Duration ttl : new Duration[] { Duration.ofSeconds(59), Duration.ofMinutes(61), Duration.ZERO }) {
            assertThatThrownBy(() -> TestStorage.service(mock(S3Client.class), credentials, "a/", ttl))
                    .isInstanceOf(IllegalStateException.class);
        }
        for (String prefix : new String[] { "", "/", "/a/", "a", "a/../b/", "A/" }) {
            assertThatThrownBy(() -> TestStorage.service(mock(S3Client.class), credentials, prefix, Duration.ofMinutes(10)))
                    .as(prefix).isInstanceOf(IllegalStateException.class);
        }
    }
}
