package com.jade.catalogservice.s3;

import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.stereotype.Controller;

import com.jade.catalogservice.product.ProductImage;

/** Signs at read time, after any cache, for whoever the product query was already allowed to answer. */
@Controller
public class ProductImageUrlResolver {

    private final S3Service s3Service;

    public ProductImageUrlResolver(S3Service s3Service) {
        this.s3Service = s3Service;
    }

    @SchemaMapping(typeName = "ProductImage", field = "url")
    public String url(ProductImage image) {
        return s3Service.viewUrl(image);
    }
}
