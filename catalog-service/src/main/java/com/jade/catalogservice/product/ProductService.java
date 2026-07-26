package com.jade.catalogservice.product;

import java.util.List;
import java.util.Objects;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.catalogservice.category.Category;
import com.jade.catalogservice.category.CategoryRepository;
import com.jade.catalogservice.client.InventoryServiceClient;
import com.jade.catalogservice.client.SellerServiceClient;
import com.jade.catalogservice.exception.ForbiddenException;
import com.jade.catalogservice.exception.ResourceNotFoundException;
import com.jade.catalogservice.redis.ProductCacheSerializer;
import com.jade.catalogservice.redis.ProductCacheService;

import jakarta.transaction.Transactional;

@Service
public class ProductService {

    private final ProductRepository productRepository;
    private final SellerServiceClient sellerServiceClient;
    private final ProductCacheService productCacheService;
    private final ProductCacheSerializer productCacheSerializer;
    private final CategoryRepository categoryRepository;
    private final InventoryServiceClient inventoryServiceClient;

    public ProductService(ProductRepository productRepository, SellerServiceClient sellerServiceClient,
            ProductCacheService productCacheService, ProductCacheSerializer productCacheSerializer,
            CategoryRepository categoryRepository, InventoryServiceClient inventoryServiceClient) {
        this.productRepository = productRepository;
        this.sellerServiceClient = sellerServiceClient;
        this.productCacheService = productCacheService;
        this.productCacheSerializer = productCacheSerializer;
        this.categoryRepository = categoryRepository;
        this.inventoryServiceClient = inventoryServiceClient;
    }

    /**
     * Returns a product by id from Redis cache if exists, otherwise from MySQL,
     * then caches the result
     */
    public @NonNull Product findById(@NonNull Long id) {
        String cachedProductJson = productCacheService.getCachedProduct(id);

        if (cachedProductJson != null) {
            return Objects.requireNonNull(productCacheSerializer.deserialize(cachedProductJson));
        }

        Product product = productRepository.findByIdWithDetails(id)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found with id: " + id));

        String productJson = Objects.requireNonNull(productCacheSerializer.serialize(product));
        productCacheService.cacheProduct(id, productJson);
        return Objects.requireNonNull(product);
    }

    /**
     * Returns every product in the catalog
     */
    public List<Product> findAllProducts() {
        return productRepository.findAll();
    }

    /**
     * Returns all products in a category
     */
    public List<Product> findAllProductsByCategory(Long categoryId) {
        return productRepository.findByCategoryId(categoryId);
    }

    /**
     * Returns all products listed by a seller
     */
    public List<Product> findAllProductsBySeller(Long sellerId) {
        return productRepository.findBySellerId(sellerId);
    }

    /**
     * Searches products by keyword, or returns all products when keyword is blank
     */
    public List<Product> searchProducts(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return findAllProducts();
        }
        return productRepository.findByNameContainingIgnoreCase(keyword);
    }

    /**
     * Ensures the logged-in seller owns this product before a mutation
     */
    public void validateCurrentUserIsProductOwner(Product product) {
        var sellerProfile = sellerServiceClient.getMySellerProfile();
        if (!product.getSellerId().equals(sellerProfile.id())) {
            throw new ForbiddenException("You do not have permission to modify this product");
        }
    }

    /**
     * Attaches image URLs to a product before it is saved
     */
    private void addImages(Product product, List<String> urls) {
        for (String url : urls) {
            product.addImage(new ProductImage(product, url));
        }
    }

    /**
     * Creates a product for the current seller and initializes inventory stock
     */
    public Product createProduct(CreateProductRequest request) {
        var sellerProfile = sellerServiceClient.getMySellerProfile();
        Long categoryId = Objects.requireNonNull(request.categoryId(), "Category id is required");
        Category category = categoryRepository.findById(categoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Category not found with id: " + categoryId));

        Product product = new Product(sellerProfile.id(), request.name(), request.description(), category,
                request.price(), request.quantity());
        addImages(product, request.url());

        Product savedProduct = productRepository.save(product);
        inventoryServiceClient.createInventory(savedProduct.getId(), request.quantity());
        productCacheService.removeProduct(savedProduct.getId());
        return savedProduct;
    }

    /**
     * Updates a product owned by the current seller and refreshes inventory when
     * quantity changes
     */
    @Transactional
    public Product updateProduct(@NonNull Long productId, UpdateProductRequest request) {
        Product product = findById(productId);
        validateCurrentUserIsProductOwner(product);

        if (request.name() != null && !request.name().isBlank()) {
            product.setName(request.name());
        }

        if (request.description() != null && !request.description().isBlank()) {
            product.setDescription(request.description());
        }

        if (request.price() != null) {
            product.setPrice(request.price());
        }

        if (request.quantity() != null) {
            product.setQuantity(request.quantity());
            inventoryServiceClient.updateAvailableQuantity(productId, request.quantity());
        }

        if (request.category() != null) {
            product.setCategory(request.category());
        }

        if (request.urls() != null) {
            product.removeImages();
            addImages(product, request.urls());
        }

        Product savedProduct = productRepository.save(product);
        productCacheService.removeProduct(savedProduct.getId());
        return savedProduct;
    }

    /**
     * Deletes a product owned by the current seller and clears its cache entry
     */
    @Transactional
    public boolean deleteProduct(@NonNull Long productId) {
        Product product = findById(productId);
        validateCurrentUserIsProductOwner(product);
        productRepository.delete(product);
        productCacheService.removeProduct(productId);
        return true;
    }
}
