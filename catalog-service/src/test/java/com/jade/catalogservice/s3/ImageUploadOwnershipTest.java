package com.jade.catalogservice.s3;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.exception.ForbiddenException;
import com.jade.catalogservice.product.Product;
import com.jade.catalogservice.product.ProductRepository;
import com.jade.catalogservice.product.ProductService;

/** Product image ownership: the owner check runs before any file handling or S3 access. */
class ImageUploadOwnershipTest {

    S3Service s3 = mock(S3Service.class);
    ProductService productService = mock(ProductService.class);
    ProductRepository productRepository = mock(ProductRepository.class);
    ImageUploadService service = new ImageUploadService(s3, productService, productRepository,
            new ProductImageValidator(5_242_880, 12_000_000, 8000));

    @Test
    void nonOwnerIsRejectedBeforeAnythingIsUploadedOrSaved() {
        Product product = new Product(5L, "Synthetic", "synthetic", new Category("c", "d"), BigDecimal.ONE, 1);
        when(productService.findForUpdate(10L)).thenReturn(product);
        doThrow(new ForbiddenException("You do not have permission to modify this product"))
                .when(productService).validateCurrentUserIsProductOwner(product);

        var file = new MockMultipartFile("file", "a.png", "image/png", new byte[] { 1, 2, 3 });
        assertThrows(ForbiddenException.class, () -> service.uploadProductImage(10L, file));

        verifyNoInteractions(s3);
        verify(productRepository, never()).save(any());
    }
}
