package com.jade.catalogservice.product;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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

import jakarta.transaction.Transactional;

@Service
public class ProductService {

    private final ProductRepository productRepository;
    private final SellerServiceClient sellerServiceClient;
    private final ProductCacheService productCacheService;
    private final ProductCacheSerializer productCacheSerializer;
    private final CategoryRepository categoryRepository;
    private final InventoryServiceClient inventoryServiceClient;
    private final ProductEventProducer productEventProducer;

    public ProductService(ProductRepository productRepository, SellerServiceClient sellerServiceClient,
            ProductCacheService productCacheService, ProductCacheSerializer productCacheSerializer,
            CategoryRepository categoryRepository, InventoryServiceClient inventoryServiceClient,
            ProductEventProducer productEventProducer) {
        this.productRepository = productRepository;
        this.sellerServiceClient = sellerServiceClient;
        this.productCacheService = productCacheService;
        this.productCacheSerializer = productCacheSerializer;
        this.categoryRepository = categoryRepository;
        this.inventoryServiceClient = inventoryServiceClient;
        this.productEventProducer = productEventProducer;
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

        String generation = productCacheService.generation(id); // before the database read
        Product product = productRepository.findByIdWithDetails(id)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found with id: " + id));

        ensureProductSellerIsActive(product);

        String productJson = Objects.requireNonNull(productCacheSerializer.serialize(product));
        productCacheService.cacheProductIfCurrent(id, productJson, generation);
        return Objects.requireNonNull(product);
    }

    /**
     * Returns every product in the catalog
     */
    public List<Product> findAllProducts() {
        return filterVisibleProducts(productRepository.findAll());
    }

    /**
     * Returns all products in a category
     */
    public List<Product> findAllProductsByCategory(Long categoryId) {
        return filterVisibleProducts(productRepository.findByCategoryId(categoryId));
    }

    /**
     * Returns all products listed by a seller
     */
    public List<Product> findAllProductsBySeller(Long sellerId) {
        return filterVisibleProducts(productRepository.findBySellerId(sellerId));
    }

    /**
     * Searches products by keyword, or returns all products when keyword is blank
     */
    public List<Product> searchProducts(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return findAllProducts();
        }
        return filterVisibleProducts(productRepository.findByNameContainingIgnoreCase(keyword));
    }

    /**
     * Excludes products whose seller profile has been deactivated
     */
    private List<Product> filterVisibleProducts(List<Product> products) {
        Map<Long, Boolean> sellerActiveCache = new HashMap<>();
        return products.stream()
                .filter(product -> isSellerActive(product.getSellerId(), sellerActiveCache))
                .collect(Collectors.toList());
    }

    /**
     * Hides a product when its seller is inactive by throwing 404
     */
    private void ensureProductSellerIsActive(Product product) {
        if (!isSellerActive(product.getSellerId(), new HashMap<>())) {
            throw new ResourceNotFoundException("Product not found with id: " + product.getId());
        }
    }

    /**
     * Returns whether a seller profile is active, caching lookups within one
     * request
     */
    private boolean isSellerActive(Long sellerProfileId, Map<Long, Boolean> cache) {
        return cache.computeIfAbsent(sellerProfileId, id -> sellerServiceClient.getSellerProfile(id).active());
    }

    /**
     * Blocks seller mutations when the current seller profile is deactivated
     */
    private void ensureSellerIsActive(SellerProfileDto sellerProfile) {
        if (!sellerProfile.active()) {
            throw new ValidationException("Seller profile is deactivated");
        }
    }

    /**
     * Ensures the logged-in seller owns this product before a mutation
     */
    public void validateCurrentUserIsProductOwner(Product product) {
        var sellerProfile = sellerServiceClient.getMySellerProfile();
        ensureSellerIsActive(sellerProfile);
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
        ensureSellerIsActive(sellerProfile);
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

        // resolve the new category before changing anything or calling inventory-service
        Category newCategory = null;
        if (request.categoryId() != null) {
            Long newCategoryId = request.categoryId();
            newCategory = categoryRepository.findById(newCategoryId)
                    .orElseThrow(() -> new ResourceNotFoundException("Category not found with id: " + newCategoryId));
        }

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

        if (newCategory != null) {
            product.setCategory(newCategory);
        }

        if (request.urls() != null) {
            product.removeImages();
            addImages(product, request.urls());
        }

        Product savedProduct = productRepository.save(product);
        evictAfterCommit(savedProduct.getId());
        productEventProducer.publishProductUpdated(savedProduct);
        return savedProduct;
    }

    /** Evicting before the commit would let a concurrent read cache the old row again. */
    private void evictAfterCommit(Long productId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            productCacheService.removeProduct(productId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                productCacheService.removeProduct(productId);
            }
        });
    }

    /**
     * Deletes a product owned by the current seller and clears its cache entry
     */
    @Transactional
    public boolean deleteProduct(@NonNull Long productId) {
        Product product = findById(productId);
        validateCurrentUserIsProductOwner(product);
        productRepository.delete(product);
        evictAfterCommit(productId);
        return true;
    }
}
