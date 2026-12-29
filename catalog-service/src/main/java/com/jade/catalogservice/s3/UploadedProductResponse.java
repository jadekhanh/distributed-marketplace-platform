package com.jade.catalogservice.s3;

import java.util.List;

import com.jade.catalogservice.product.Product;

/** Answer to an image upload. The entity itself is not serializable (product and images refer to each other). */
public record UploadedProductResponse(Long id, Long sellerId, String name, List<Image> images) {

    public record Image(Long id, String url) {
    }

    static UploadedProductResponse from(Product product, S3Service s3) {
        return new UploadedProductResponse(product.getId(), product.getSellerId(), product.getName(),
                product.getImages().stream().map(i -> new Image(i.getId(), s3.viewUrl(i))).toList());
    }
}
