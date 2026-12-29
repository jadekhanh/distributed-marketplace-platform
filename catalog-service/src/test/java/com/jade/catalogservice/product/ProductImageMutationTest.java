package com.jade.catalogservice.product;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.category.CategoryRepository;
import com.jade.catalogservice.client.InventoryServiceClient;
import com.jade.catalogservice.client.SellerServiceClient;
import com.jade.catalogservice.client.SellerServiceClient.SellerProfileDto;
import com.jade.catalogservice.exception.ForbiddenException;
import com.jade.catalogservice.exception.ValidationException;
import com.jade.catalogservice.kafka.ProductEventProducer;
import com.jade.catalogservice.redis.ProductCacheSerializer;
import com.jade.catalogservice.redis.ProductCacheService;
import com.jade.catalogservice.s3.ProductImageType;
import com.jade.catalogservice.s3.S3Service;
import com.jade.catalogservice.s3.TestStorage;

/** What a seller can and cannot do with image URLs. Seller 5 owns product 10; product 11 is someone else's. */
class ProductImageMutationTest {

    private static final String EXTERNAL = "https://images.example.test/a.png";

    private final ProductRepository repository = mock(ProductRepository.class);
    private final SellerServiceClient sellers = mock(SellerServiceClient.class);
    private final ProductCacheService cache = mock(ProductCacheService.class);
    private final InventoryServiceClient inventory = mock(InventoryServiceClient.class);
    private final CategoryRepository categories = mock(CategoryRepository.class);
    private final S3Service storage = TestStorage.service();
    private final ProductService service = new ProductService(repository, sellers, cache,
            mock(ProductCacheSerializer.class), categories, inventory, mock(ProductEventProducer.class), storage);

    private final Product product = new Product(5L, "Synthetic", "synthetic", new Category("c", "d"), BigDecimal.ONE, 1);
    private ProductImage uploaded;
    private ProductImage external;

    @BeforeEach
    void setUp() {
        product.setId(10L);
        String key = storage.buildProductImageKey(10L, ProductImageType.PNG);
        uploaded = ProductImage.managed(product, storage.buildObjectUrl(key), key);
        external = new ProductImage(product, EXTERNAL);
        product.addImage(uploaded);
        product.addImage(external);
        when(repository.findByIdWithDetails(10L)).thenReturn(Optional.of(product));
        when(repository.save(any(Product.class))).thenAnswer(i -> i.getArgument(0));
        when(sellers.getSellerProfile(5L)).thenReturn(new SellerProfileDto(5L, 50L, "Owner", true));
        when(sellers.getMySellerProfile()).thenReturn(new SellerProfileDto(5L, 50L, "Owner", true));
    }

    private static UpdateProductRequest images(String... urls) {
        return new UpdateProductRequest(null, null, null, null, null, List.of(urls));
    }

    @Test
    void resendingTheSignedUrlKeepsTheUploadedImageAndStoresNoSignature() {
        service.updateProduct(10L, images(storage.viewUrl(uploaded), EXTERNAL));

        assertThat(product.getImages()).containsExactly(uploaded, external);
        assertThat(uploaded.getUrl()).doesNotContain("X-Amz-");
    }

    @Test
    void imagesCanBeRemovedAndExternalOnesAdded() {
        service.updateProduct(10L, images(EXTERNAL, "https://images.example.test/b.png",
                "https://images.example.test/b.png"));

        assertThat(product.getImages()).extracting(ProductImage::getUrl)
                .containsExactly(EXTERNAL, "https://images.example.test/b.png");
        assertThat(product.getImages()).extracting(ProductImage::getObjectKey).containsOnlyNulls();
    }

    @Test
    void anotherProductsPrivateObjectCannotBeAttached() {
        String theirs = storage.buildObjectUrl(storage.buildProductImageKey(11L, ProductImageType.PNG));

        for (String url : new String[] { theirs, theirs + "?X-Amz-Signature=abc", "   " }) {
            assertThatThrownBy(() -> service.updateProduct(10L, images(EXTERNAL, url)))
                    .isInstanceOf(ValidationException.class);
        }
        assertThat(product.getImages()).containsExactly(uploaded, external);
        verify(repository, never()).save(any());
        verifyNoInteractions(inventory);
    }

    @Test
    void aNewProductCannotNameAPrivateObjectEither() {
        when(categories.findById(1L)).thenReturn(Optional.of(new Category("c", "d")));
        String theirs = storage.buildObjectUrl(storage.buildProductImageKey(11L, ProductImageType.PNG));

        assertThatThrownBy(() -> service.createProduct(
                new CreateProductRequest("n", "d", BigDecimal.ONE, 1, 1L, List.of(theirs))))
                .isInstanceOf(ValidationException.class);
        verify(repository, never()).save(any());
        verifyNoInteractions(inventory);
    }

    @Test
    void anotherSellerCannotChangeImages() {
        when(sellers.getMySellerProfile()).thenReturn(new SellerProfileDto(6L, 60L, "Other", true));

        assertThatThrownBy(() -> service.updateProduct(10L, images(EXTERNAL))).isInstanceOf(ForbiddenException.class);
        assertThat(product.getImages()).containsExactly(uploaded, external);
    }

    @Test
    void mutationsNeverSaveACachedCopy() {
        when(cache.getCachedProduct(10L)).thenReturn("{\"stale\":true}");

        service.updateProduct(10L, images(EXTERNAL));

        verify(cache, never()).getCachedProduct(10L);
        verify(repository).save(product);
    }
}
