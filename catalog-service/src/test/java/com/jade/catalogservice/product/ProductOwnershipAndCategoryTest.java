package com.jade.catalogservice.product;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.category.CategoryRepository;
import com.jade.catalogservice.client.InventoryServiceClient;
import com.jade.catalogservice.client.SellerServiceClient;
import com.jade.catalogservice.client.SellerServiceClient.SellerProfileDto;
import com.jade.catalogservice.exception.ForbiddenException;
import com.jade.catalogservice.exception.ResourceNotFoundException;
import com.jade.catalogservice.exception.ValidationException;
import com.jade.catalogservice.kafka.ProductEventProducer;
import com.jade.catalogservice.redis.ProductCacheSerializer;
import com.jade.catalogservice.redis.ProductCacheService;

/**
 * Seller ownership and category changes in ProductService, with synthetic data and test doubles
 * for every collaborator. Seller profile 5 owns the product; profile 6 is another seller.
 */
class ProductOwnershipAndCategoryTest {

    ProductRepository productRepository = mock(ProductRepository.class);
    SellerServiceClient sellerClient = mock(SellerServiceClient.class);
    ProductCacheService cache = mock(ProductCacheService.class);
    ProductCacheSerializer serializer = mock(ProductCacheSerializer.class);
    CategoryRepository categoryRepository = mock(CategoryRepository.class);
    InventoryServiceClient inventoryClient = mock(InventoryServiceClient.class);
    ProductEventProducer events = mock(ProductEventProducer.class);
    ProductService service;

    Category plushies = category(1L, "Plushies");
    Category toys = category(2L, "Toys");
    Product product;

    static Category category(long id, String name) {
        Category c = new Category(name, "synthetic");
        ReflectionTestUtils.setField(c, "id", id);
        return c;
    }

    @BeforeEach
    void setUp() {
        service = new ProductService(productRepository, sellerClient, cache, serializer, categoryRepository,
                inventoryClient, events, com.jade.catalogservice.s3.TestStorage.service());
        product = new Product(5L, "Synthetic Plush", "synthetic", plushies, new BigDecimal("9.99"), 3);
        product.setId(10L);
        when(cache.getCachedProduct(10L)).thenReturn(null);
        when(productRepository.findByIdWithDetails(10L)).thenReturn(Optional.of(product));
        when(sellerClient.getSellerProfile(5L)).thenReturn(new SellerProfileDto(5L, 50L, "Owner Store", true));
        when(serializer.serialize(any())).thenReturn("{}");
        when(productRepository.save(any(Product.class))).thenAnswer(i -> i.getArgument(0));
        when(categoryRepository.findById(2L)).thenReturn(Optional.of(toys));
    }

    private void actingAs(long sellerProfileId, boolean active) {
        when(sellerClient.getMySellerProfile())
                .thenReturn(new SellerProfileDto(sellerProfileId, sellerProfileId * 10, "Store " + sellerProfileId, active));
    }

    private UpdateProductRequest categoryOnly(Long categoryId) {
        return new UpdateProductRequest(null, null, null, null, categoryId, null);
    }

    @Test
    void ownerCanMoveTheirProductToAnotherCategory() {
        actingAs(5L, true);

        Product saved = service.updateProduct(10L, categoryOnly(2L));

        assertSame(toys, saved.getCategory());
        verify(productRepository).save(product);
        verify(cache).removeProduct(10L);
        verifyNoInteractions(inventoryClient); // category change alone must not touch stock
    }

    @Test
    void omittedCategoryKeepsTheCurrentOne() {
        actingAs(5L, true);
        Product saved = service.updateProduct(10L, new UpdateProductRequest("Renamed", null, null, null, null, null));
        assertSame(plushies, saved.getCategory());
        assertEquals("Renamed", saved.getName());
        verify(categoryRepository, never()).findById(any());
    }

    @Test
    void anotherSellerCannotChangeTheCategoryOrAnythingElse() {
        actingAs(6L, true);

        assertThrows(ForbiddenException.class, () -> service.updateProduct(10L, categoryOnly(2L)));
        assertThrows(ForbiddenException.class, () -> service.updateProduct(10L,
                new UpdateProductRequest("Hijacked", null, new BigDecimal("0.01"), 999, 2L, null)));

        assertSame(plushies, product.getCategory());
        assertEquals("Synthetic Plush", product.getName());
        verify(productRepository, never()).save(any());
        verify(categoryRepository, never()).findById(any());
        verifyNoInteractions(inventoryClient, events);
    }

    @Test
    void unknownCategoryIsRejectedBeforeAnySideEffect() {
        actingAs(5L, true);
        when(categoryRepository.findById(99L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.updateProduct(10L,
                new UpdateProductRequest("New name", null, null, 50, 99L, null)));

        assertEquals("Synthetic Plush", product.getName()); // nothing was applied
        verifyNoInteractions(inventoryClient, events);
        verify(productRepository, never()).save(any());
    }

    @Test
    void deactivatedOwnerCannotUpdate() {
        actingAs(5L, false);
        assertThrows(ValidationException.class, () -> service.updateProduct(10L, categoryOnly(2L)));
        verify(productRepository, never()).save(any());
    }

    @Test
    void anotherSellerCannotDelete() {
        actingAs(6L, true);
        assertThrows(ForbiddenException.class, () -> service.deleteProduct(10L));
        verify(productRepository, never()).delete(any());
    }

    @Test
    void ownerCanDelete() {
        actingAs(5L, true);
        service.deleteProduct(10L);
        verify(productRepository).delete(product);
    }

    @Test
    void ownershipCheckIsTheSameOneImageUploadUses() {
        actingAs(6L, true);
        assertThrows(ForbiddenException.class, () -> service.validateCurrentUserIsProductOwner(product));
        actingAs(5L, true);
        service.validateCurrentUserIsProductOwner(product); // no exception
    }
}
