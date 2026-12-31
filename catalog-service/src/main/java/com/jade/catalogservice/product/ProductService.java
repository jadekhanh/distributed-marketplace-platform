package com.jade.catalogservice.product;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import com.jade.catalogservice.s3.S3Service;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.jade.internalauth.http.RemoteFailure;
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

    private static final Logger log = LoggerFactory.getLogger(ProductService.class);
    private static final long SELLER_WARNING_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
    private final Map<String, Long> lastSellerWarning = new ConcurrentHashMap<>();

    private final ProductRepository productRepository;
    private final SellerServiceClient sellerServiceClient;
    private final ProductCacheService productCacheService;
    private final ProductCacheSerializer productCacheSerializer;
    private final CategoryRepository categoryRepository;
    private final InventoryServiceClient inventoryServiceClient;
    private final ProductEventProducer productEventProducer;
    private final S3Service s3Service;

    public ProductService(ProductRepository productRepository, SellerServiceClient sellerServiceClient,
            ProductCacheService productCacheService, ProductCacheSerializer productCacheSerializer,
            CategoryRepository categoryRepository, InventoryServiceClient inventoryServiceClient,
            ProductEventProducer productEventProducer, S3Service s3Service) {
        this.productRepository = productRepository;
        this.sellerServiceClient = sellerServiceClient;
        this.productCacheService = productCacheService;
        this.productCacheSerializer = productCacheSerializer;
        this.categoryRepository = categoryRepository;
        this.inventoryServiceClient = inventoryServiceClient;
        this.productEventProducer = productEventProducer;
        this.s3Service = s3Service;
    }

    /**
     * Returns a product by id from Redis cache if exists, otherwise from MySQL,
     * then caches the result. The seller is checked on every read: the cache holds the product, never whether
     * it may be shown.
     */
    public @NonNull Product findById(@NonNull Long id) {
        String cachedProductJson = productCacheService.getCachedProduct(id);

        if (cachedProductJson != null) {
            Product cached = Objects.requireNonNull(productCacheSerializer.deserialize(cachedProductJson));
            ensureProductSellerIsActive(cached);
            return cached;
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
     * The product as stored, for mutations. A cached copy is only fit for reading: saving one would rewrite
     * rows from a snapshot.
     */
    public @NonNull Product findForUpdate(@NonNull Long id) {
        Product product = productRepository.findByIdWithDetails(id)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found with id: " + id));
        ensureProductSellerIsActive(product);
        return product;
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
     * Excludes products whose seller profile has been deactivated or deleted
     */
    private List<Product> filterVisibleProducts(List<Product> products) {
        Map<Long, Boolean> sellerActiveCache = new HashMap<>();
        return products.stream()
                .filter(product -> isSellerActive(product.getSellerId(), sellerActiveCache))
                .collect(Collectors.toList());
    }

    /**
     * Hides a product when its seller is inactive or gone by throwing 404
     */
    private void ensureProductSellerIsActive(Product product) {
        if (!isSellerActive(product.getSellerId(), new HashMap<>())) {
            throw new ResourceNotFoundException("Product not found with id: " + product.getId());
        }
    }

    /**
     * Returns whether a seller profile is active, caching lookups within one
     * request. Only a 404 means the seller is gone; any other failure propagates, so that an outage is never
     * mistaken for a deletion.
     */
    private boolean isSellerActive(Long sellerProfileId, Map<Long, Boolean> cache) {
        return cache.computeIfAbsent(sellerProfileId, id -> {
            try {
                return sellerServiceClient.getSellerProfile(id).active();
            } catch (WebClientResponseException.NotFound e) {
                // profiles are never deleted, so this points at bad data or a wrong seller-service address
                warnSellerLookup(id, "seller not found");
                return false;
            } catch (RuntimeException e) {
                warnSellerLookup(id, RemoteFailure.classify(e).map(Enum::name).orElse(e.getClass().getSimpleName()));
                throw e;
            }
        });
    }

    /** One line per kind of failure per interval, with no address, header or body from the other service. */
    private void warnSellerLookup(Long sellerProfileId, String kind) {
        long now = System.nanoTime();
        Long last = lastSellerWarning.get(kind);
        if (last == null || now - last >= SELLER_WARNING_INTERVAL_NANOS) {
            lastSellerWarning.put(kind, now);
            log.warn("Seller lookup for product visibility: {} (seller {}); repeats are not logged for a minute",
                    kind, sellerProfileId);
        }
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
            product.addImage(externalImage(product, url));
        }
    }

    /** A seller-supplied URL is stored as text only: never signed, never fetched. */
    private ProductImage externalImage(Product product, String url) {
        if (url == null || url.isBlank() || s3Service.isRefusedExternalUrl(url)) {
            throw new ValidationException("Image URL is not allowed");
        }
        return new ProductImage(product, url);
    }

    /**
     * The images a product would have after an update. An entry naming one of this product's current images
     * keeps that row (a client may send back the signed URL it was given); any other entry is a new external URL.
     * Other products' images cannot be named: only this product's rows are looked at.
     */
    private Set<ProductImage> plannedImages(Product product, List<String> urls) {
        Set<ProductImage> planned = new LinkedHashSet<>();
        Set<String> added = new HashSet<>();
        for (String url : urls) {
            Optional<ProductImage> current = product.getImages().stream()
                    .filter(image -> image.getUrl().equals(url)
                            || (image.getObjectKey() != null && url != null
                                    && url.startsWith(image.getUrl() + "?")))
                    .findFirst();
            if (current.isPresent()) {
                planned.add(current.get());
            } else if (added.add(url)) {
                planned.add(externalImage(product, url));
            }
        }
        return planned;
    }

    /**
     * Creates a product for the current seller and initializes inventory stock. The product is committed only once
     * inventory-service has accepted the stock, so a failure leaves nothing behind and the same name can be used
     * again. If inventory recorded the stock and the answer was lost, its row is for an id that is never reused
     * (MySQL does not hand out a rolled-back id again), so nothing is deleted on an unknown outcome.
     */
    @Transactional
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
        evictAfterCommit(savedProduct.getId());
        return savedProduct;
    }

    /**
     * Updates a product owned by the current seller and refreshes inventory when
     * quantity changes
     */
    @Transactional
    public Product updateProduct(@NonNull Long productId, UpdateProductRequest request) {
        Product product = findForUpdate(productId);
        validateCurrentUserIsProductOwner(product);

        // refuse a bad image list before changing anything or calling inventory-service
        Set<ProductImage> images = request.urls() == null ? null : plannedImages(product, request.urls());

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

        if (images != null) {
            product.getImages().removeIf(image -> !images.contains(image));
            images.stream().filter(image -> !product.getImages().contains(image)).forEach(product::addImage);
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
        Product product = findForUpdate(productId);
        validateCurrentUserIsProductOwner(product);
        productRepository.delete(product);
        evictAfterCommit(productId);
        return true;
    }
}
