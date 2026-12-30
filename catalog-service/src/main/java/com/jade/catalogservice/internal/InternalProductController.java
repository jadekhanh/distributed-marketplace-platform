package com.jade.catalogservice.internal;

import org.springframework.security.access.prepost.PreAuthorize;
import java.math.BigDecimal;
import java.util.List;
import java.util.stream.IntStream;

import org.springframework.http.HttpStatus;
import org.springframework.lang.NonNull;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.jade.catalogservice.exception.ResourceNotFoundException;
import com.jade.catalogservice.product.Product;
import com.jade.catalogservice.product.ProductService;
import com.jade.catalogservice.product.StockReader;

/**
 * REST controller - maps HTTP requests to Java methods and returns JSON
 * responses
 * This internal controller exposes product lookups for other microservices
 * (cart-service, review-service, seller-service) via their CatalogServiceClient
 * classes
 */
@RestController
@RequestMapping("/internal/products")
public class InternalProductController {

    private final ProductService productService;
    private final StockReader stockReader;

    public InternalProductController(ProductService productService, StockReader stockReader) {
        this.productService = productService;
        this.stockReader = stockReader;
    }

    /**
     * Returns one product by id for cart, review, and checkout validation
     */
    @GetMapping("/{id}")
    @PreAuthorize("hasAnyAuthority('SERVICE_cart-service','SERVICE_review-service')")
    public ProductResponse getProduct(@PathVariable @NonNull Long id) {
        Product product = productService.findById(id);
        return toResponse(product);
    }

    /**
     * Returns all products listed by a seller for the seller dashboard
     */
    @GetMapping("/by-seller/{sellerId}")
    @PreAuthorize("hasAuthority('SERVICE_seller-service')")
    public List<ProductSummaryResponse> getProductsBySeller(@PathVariable Long sellerId) {
        List<Product> products = productService.findAllProductsBySeller(sellerId);
        List<Integer> stock = stockReader.sellableQuantities(products);
        return IntStream.range(0, products.size())
                .mapToObj(i -> new ProductSummaryResponse(
                        products.get(i).getId(),
                        products.get(i).getName(),
                        products.get(i).getPrice(),
                        stock.get(i)))
                .toList();
    }

    /**
     * A product that does not exist or is no longer offered is a 404, so that callers can tell it apart from a
     * failure here
     */
    @ExceptionHandler(ResourceNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public void productNotFound() {
    }

    /**
     * Maps a Product entity to the full JSON response shape
     */
    private ProductResponse toResponse(Product product) {
        return new ProductResponse(
                product.getId(),
                product.getName(),
                product.getPrice(),
                stockReader.sellableQuantities(List.of(product)).get(0),
                product.getSellerId());
    }

    public record ProductResponse(Long id, String name, BigDecimal price, Integer quantity, Long sellerProfileId) {
    }

    public record ProductSummaryResponse(Long id, String name, BigDecimal price, Integer quantity) {
    }
}
