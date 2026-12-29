package com.jade.catalogservice.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;

import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.product.Product;
import com.jade.catalogservice.product.ProductRepository;
import com.jade.catalogservice.product.ProductService;

import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/** Only real JPEG and PNG files reach storage. Images are generated here; storage is mocked. */
class ProductImageUploadValidationTest {

    private final S3Client client = mock(S3Client.class);
    private final ProductService productService = mock(ProductService.class);
    private final ProductRepository repository = mock(ProductRepository.class);
    private final ImageUploadService service = new ImageUploadService(TestStorage.service(client), productService,
            repository, new ProductImageValidator(200_000, 10_000, 500));

    private static byte[] image(String format, int width, int height) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), format, out);
        return out.toByteArray();
    }

    private void upload(String name, String contentType, byte[] bytes) {
        Product product = new Product(5L, "Synthetic", "synthetic", new Category("c", "d"), BigDecimal.ONE, 1);
        when(productService.findForUpdate(10L)).thenReturn(product);
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        service.uploadProductImage(10L, new MockMultipartFile("file", name, contentType, bytes));
    }

    private void rejected(String contentType, byte[] bytes, String reason) {
        assertThatThrownBy(() -> upload("a.png", contentType, bytes))
                .isInstanceOf(InvalidImageException.class).hasMessageContaining(reason);
        verify(client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        verify(repository, never()).save(any());
    }

    @Test
    void pngAndJpegAreStoredUnderServerChosenKeys() throws IOException {
        upload("../../etc/<script>.svg", "image/png", image("png", 20, 20));
        upload("photo", "image/jpeg", image("jpg", 20, 20));

        var requests = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(client, org.mockito.Mockito.times(2)).putObject(requests.capture(), any(RequestBody.class));
        assertThat(requests.getAllValues().get(0).key()).matches("deployment/products/10/[0-9a-f-]{36}\\.png");
        assertThat(requests.getAllValues().get(0).contentType()).isEqualTo("image/png");
        assertThat(requests.getAllValues().get(1).key()).matches("deployment/products/10/[0-9a-f-]{36}\\.jpg");
        assertThat(requests.getAllValues().get(1).contentType()).isEqualTo("image/jpeg");
    }

    @Test
    void svgAndOtherTypesAreRejected() throws IOException {
        byte[] svg = "<svg xmlns='http://www.w3.org/2000/svg'><script/></svg>".getBytes(StandardCharsets.UTF_8);
        rejected("image/svg+xml", svg, "Only JPEG and PNG");
        rejected("image/png", svg, "Only JPEG and PNG");
        rejected("image/gif", image("gif", 4, 4), "Only JPEG and PNG");
    }

    @Test
    void declaredTypeMustMatchTheContent() throws IOException {
        rejected("image/jpeg", image("png", 4, 4), "does not match");
        rejected("text/html", image("png", 4, 4), "does not match");
        rejected(null, image("png", 4, 4), "does not match");
    }

    @Test
    void damagedImagesAreRejected() throws IOException {
        byte[] png = image("png", 40, 40);
        byte[] jpg = image("jpg", 40, 40);
        rejected("image/png", Arrays.copyOf(png, png.length / 2), "damaged");
        rejected("image/jpeg", Arrays.copyOf(jpg, jpg.length / 2), "damaged");
        rejected("image/png", new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 1, 2 }, "damaged");
    }

    @Test
    void oversizedFilesAndDimensionsAreRejected() throws IOException {
        rejected("image/png", new byte[200_001], "too large");
        rejected("image/png", image("png", 501, 2), "dimensions");
        rejected("image/png", image("png", 200, 200), "dimensions");
        rejected("image/png", new byte[0], "required");
    }

    @Test
    void storageErrorsDoNotReachTheCaller() {
        var response = new ImageUploadController(service)
                .storageFailed(SdkClientException.create("Unable to load credentials from secret-provider"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody().toString()).doesNotContain("secret-provider", "credentials");
    }

    @Test
    void storageFailureLeavesTheProductUnchanged() throws IOException {
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(SdkClientException.create("synthetic"));
        byte[] png = image("png", 4, 4);
        assertThatThrownBy(() -> upload("a.png", "image/png", png)).isInstanceOf(SdkClientException.class);
        verify(repository, never()).save(eq(null));
        verify(repository, never()).save(any());
    }
}
