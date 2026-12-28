package com.jade.catalogservice.s3;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;

import com.jade.catalogservice.exception.ForbiddenException;
import com.jade.catalogservice.exception.ResourceNotFoundException;

import software.amazon.awssdk.core.exception.SdkException;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.jade.catalogservice.product.Product;

/**
 * Controller for product image uploads
 * 
 * Note: use REST for file uploads because multipart file handling is simpler than GraphQL file upload in Spring
 */
@RestController
@RequestMapping("/products")
public class ImageUploadController {

    private static final Logger log = LoggerFactory.getLogger(ImageUploadController.class);

    private final ImageUploadService imageUploadService;

    /**
     * Constructor
     */
    public ImageUploadController(ImageUploadService imageUploadService) {
        this.imageUploadService = imageUploadService;
    }

    /**
     * Uploads an image for a product and attaches image url to that product
     */
    @PostMapping("/{productId}/images")
    @PreAuthorize("hasRole('SELLER')") // ownership of the product is then checked in ImageUploadService
    public Product uploadProductImage(@PathVariable Long productId, @RequestParam("file") MultipartFile file) {
        return imageUploadService.uploadProductImage(productId, file);
    }

    @ExceptionHandler(InvalidImageException.class)
    ResponseEntity<Map<String, String>> invalidImage(InvalidImageException e) {
        return error(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    ResponseEntity<Map<String, String>> notFound(ResourceNotFoundException e) {
        return error(HttpStatus.NOT_FOUND, "Product not found");
    }

    @ExceptionHandler(ForbiddenException.class)
    ResponseEntity<Map<String, String>> forbidden(ForbiddenException e) {
        return error(HttpStatus.FORBIDDEN, "You do not have permission to modify this product");
    }

    /** Storage errors can name the bucket, key, request id or credential source: log them, never return them. */
    @ExceptionHandler(SdkException.class)
    ResponseEntity<Map<String, String>> storageFailed(SdkException e) {
        log.error("Image storage failed", e);
        return error(HttpStatus.SERVICE_UNAVAILABLE, "Image storage is temporarily unavailable");
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }
}
