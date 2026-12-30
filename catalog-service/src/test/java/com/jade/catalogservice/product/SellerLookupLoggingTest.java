package com.jade.catalogservice.product;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.category.CategoryRepository;
import com.jade.catalogservice.client.InventoryServiceClient;
import com.jade.catalogservice.client.SellerServiceClient;
import com.jade.catalogservice.kafka.ProductEventProducer;
import com.jade.catalogservice.redis.ProductCacheSerializer;
import com.jade.catalogservice.redis.ProductCacheService;
import com.jade.catalogservice.s3.S3Service;

/** Unexpected seller lookup results are warned about once per kind, without downstream detail. */
@ExtendWith(OutputCaptureExtension.class)
class SellerLookupLoggingTest {

    private final ProductRepository products = mock(ProductRepository.class);
    private final SellerServiceClient sellers = mock(SellerServiceClient.class);
    private final ProductService service = new ProductService(products, sellers, mock(ProductCacheService.class),
            mock(ProductCacheSerializer.class), mock(CategoryRepository.class), mock(InventoryServiceClient.class),
            mock(ProductEventProducer.class), mock(S3Service.class));

    private static WebClientResponseException answer(int status) {
        return WebClientResponseException.create(status, "status", HttpHeaders.EMPTY,
                "secret-downstream-body".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private void oneProductOfSeller(long sellerId) {
        when(products.findAll()).thenReturn(List.of(
                new Product(sellerId, "n", "d", new Category("c", "d"), BigDecimal.ONE, 1)));
    }

    private static long warnings(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("Seller lookup for product visibility")).count();
    }

    @Test
    void repeatedFailuresOfOneKindAreLoggedOnce(CapturedOutput output) {
        oneProductOfSeller(42);
        when(sellers.getSellerProfile(any())).thenThrow(answer(500));

        for (int i = 0; i < 5; i++) {
            assertThat(catchThrowable(service::findAllProducts)).isInstanceOf(WebClientResponseException.class);
        }

        assertThat(warnings(output)).isEqualTo(1);
        assertThat(output.getAll()).contains("seller 42").doesNotContain("secret-downstream-body");
    }

    @Test
    void aMissingSellerAndARefusedCallAreEachWarnedAbout(CapturedOutput output) {
        oneProductOfSeller(43);
        when(sellers.getSellerProfile(any())).thenThrow(answer(404), answer(404), answer(401));

        assertThat(service.findAllProducts()).isEmpty();
        assertThat(service.findAllProducts()).isEmpty();
        catchThrowable(service::findAllProducts);

        assertThat(warnings(output)).isEqualTo(2);
    }
}
