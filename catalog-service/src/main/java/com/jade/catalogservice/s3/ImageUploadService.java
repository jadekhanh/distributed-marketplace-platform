package com.jade.catalogservice.s3;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.io.IOException;
import java.io.UncheckedIOException;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.jade.catalogservice.product.Product;
import com.jade.catalogservice.product.ProductImage;
import com.jade.catalogservice.product.ProductRepository;
import com.jade.catalogservice.product.ProductService;

import jakarta.transaction.Transactional;

/**
 * Service to upload product images
 * 
 * Responsibilities:
 * Validate uploaded image
 * Upload image file to S3
 * Save image URL on Product entity
 */
@Service
public class ImageUploadService {

    private static final Logger log = LoggerFactory.getLogger(ImageUploadService.class);

    private final S3Service s3Service;
    private final ProductService productService;
    private final ProductRepository productRepository;
    private final ProductImageValidator validator;

    /**
     * Constructor
     */
    public ImageUploadService(S3Service s3Service, ProductService productService, ProductRepository productRepository,
            ProductImageValidator validator) {
        this.s3Service = s3Service;
        this.productService = productService;
        this.productRepository = productRepository;
        this.validator = validator;
    }

    /**
     * Uploads an image for a product and attaches the image URL to that product
     * 
     * MultipartFile = Spring Object for a file uploaded from an HTTP request
     * Then with that object file, we can do:
     * file.getBytes() = actual image bytes
     * file.getOriginalFileName() ="milu.png"
     * file.getContentType() = "image/png"
     * file.isEmpty() = "true/false"
     */
    @Transactional
    public UploadedProductResponse uploadProductImage(Long productId, MultipartFile file) {

        // get product this image file belongs to
        // from the database, not the cache: this entity is saved
        Product product = productService.findForUpdate(productId);

        // confirms that this user owns the product
        productService.validateCurrentUserIsProductOwner(product);

        if (file == null || file.isEmpty()) {
            throw new InvalidImageException("Image file is required");
        }
        // checked before the file is read into memory
        if (file.getSize() > validator.maxBytes()) {
            throw new InvalidImageException("Image file is too large");
        }

        try {
            byte[] bytes = file.getBytes();
            ProductImageType type = validator.validate(bytes, file.getContentType());

            String imageKey = s3Service.buildProductImageKey(productId, type);
            s3Service.uploadBytes(imageKey, bytes, type.contentType());
            reportOrphanOnRollback(imageKey);

            // build image URL
            String imageUrl = s3Service.buildObjectUrl(imageKey);

            // the unsigned address and the key are stored; presigned URLs never are
            product.addImage(ProductImage.managed(product, imageUrl, imageKey));

            return UploadedProductResponse.from(productRepository.save(product), s3Service);
        }
        catch (IOException e) {
            throw new UncheckedIOException("Failed to read image file", e);
        }
    }

    /** The service may not delete objects, so an upload whose database write fails stays behind: say which. */
    private static void reportOrphanOnRollback(String key) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    log.warn("Image uploaded but not recorded; orphaned object key: {}", key);
                }
            }
        });
    }
}
