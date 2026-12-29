package com.jade.catalogservice.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.product.Product;
import com.jade.catalogservice.product.ProductRepository;
import com.jade.catalogservice.product.ProductService;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/** What an upload records, answers, logs and caches. */
@ExtendWith(OutputCaptureExtension.class)
class UploadedImageRecordTest {

    private final S3Client client = mock(S3Client.class);
    private final S3Service storage = TestStorage.service(client);
    private final ProductService products = mock(ProductService.class);
    private final ProductRepository repository = mock(ProductRepository.class);
    private final ImageUploadService service = new ImageUploadService(storage, products, repository,
            new ProductImageValidator(200_000, 10_000, 500));
    private final Product product = new Product(5L, "Synthetic", "synthetic", new Category("c", "d"), BigDecimal.ONE, 1);

    private UploadedProductResponse upload() throws IOException {
        product.setId(10L);
        when(products.findForUpdate(10L)).thenReturn(product);
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB), "png", png);
        return service.uploadProductImage(10L, new MockMultipartFile("file", "a.png", "image/png", png.toByteArray()));
    }

    @Test
    void theKeyIsRecordedAndTheAnswerCarriesASignedUrl(CapturedOutput output) throws Exception {
        UploadedProductResponse response = upload();

        var request = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(client).putObject(request.capture(), any(RequestBody.class));
        assertThat(request.getValue().bucket()).isEqualTo(TestStorage.BUCKET);
        assertThat(request.getValue().acl()).isNull(); // the object stays private
        assertThat(product.getImages()).singleElement().satisfies(image -> {
            assertThat(image.getObjectKey()).isEqualTo(request.getValue().key())
                    .matches("deployment/products/10/[0-9a-f-]{36}\\.png");
            assertThat(image.getUrl()).isEqualTo(storage.buildObjectUrl(image.getObjectKey()));
        });
        assertThat(new ObjectMapper().writeValueAsString(response)).contains("X-Amz-Signature=")
                .doesNotContain("objectKey");
        assertThat(output).doesNotContain("X-Amz-", "synthetic-secret", "synthetic-session-token");
    }

    @Test
    void theCacheHoldsTheKeyButNeverASignedUrl() throws IOException {
        upload();
        var serializer = new com.jade.catalogservice.redis.ProductCacheSerializer(new ObjectMapper().findAndRegisterModules());

        String json = serializer.serialize(product);
        Product cached = serializer.deserialize(json);

        assertThat(json).contains("deployment/products/10/").doesNotContain("X-Amz-");
        assertThat(cached.getImages()).singleElement().satisfies(image -> {
            assertThat(image.getObjectKey()).isEqualTo(product.getImages().get(0).getObjectKey());
            assertThat(storage.viewUrl(image)).contains("X-Amz-Signature=");
        });
    }

    @Test
    void anUploadThatIsNotRecordedIsReportedAsAnOrphan(CapturedOutput output) throws IOException {
        TransactionSynchronizationManager.initSynchronization();
        try {
            upload();
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        assertThat(output).contains("orphaned object key: " + product.getImages().get(0).getObjectKey())
                .doesNotContain("X-Amz-");
    }
}
