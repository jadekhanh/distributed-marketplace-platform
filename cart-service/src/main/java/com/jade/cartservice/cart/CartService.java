package com.jade.cartservice.cart;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.Optional;

import java.time.LocalDateTime;
import java.util.function.Consumer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Service;

import com.jade.cartservice.client.CatalogServiceClient;
import com.jade.cartservice.client.InventoryServiceClient;
import com.jade.cartservice.exception.ResourceNotFoundException;
import com.jade.cartservice.redis.CartCacheSerializer;
import com.jade.cartservice.redis.CartCacheService;
import com.jade.cartservice.security.CurrentUserService;

import jakarta.transaction.Transactional;
import jakarta.validation.ValidationException;

@Service
public class CartService {

    private final CartRepository cartRepository;
    private final CurrentUserService currentUserService;
    private final CatalogServiceClient catalogServiceClient;
    private final InventoryServiceClient inventoryServiceClient;
    private final CartCacheService cartCacheService;
    private final CartCacheSerializer cartCacheSerializer;
    private final TransactionTemplate transactions;

    public CartService(CartRepository cartRepository, CurrentUserService currentUserService,
            CatalogServiceClient catalogServiceClient, InventoryServiceClient inventoryServiceClient,
            CartCacheService cartCacheService, CartCacheSerializer cartCacheSerializer,
            PlatformTransactionManager transactionManager) {
        this.cartRepository = cartRepository;
        this.currentUserService = currentUserService;
        this.catalogServiceClient = catalogServiceClient;
        this.inventoryServiceClient = inventoryServiceClient;
        this.cartCacheService = cartCacheService;
        this.cartCacheSerializer = cartCacheSerializer;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * Read path: returns the current user's cart from the Redis cache when a complete, compatible entry
     * exists, otherwise loads it from MySQL and (re)writes the cache. The two paths return the same
     * ids, quantities and timestamp. Never used for mutations (see {@link #loadCartForUpdate}).
     */
    @Transactional
    public Cart getCart() {
        Long userId = currentUserService.getCurrentUserId();
        String cachedCartJson = cartCacheService.getCachedCart(userId);

        if (cachedCartJson != null) {
            Optional<Cart> cached = cartCacheSerializer.deserialize(cachedCartJson, userId);
            if (cached.isPresent()) {
                return cached.get();
            }
            cartCacheService.removeCart(userId); // incompatible or foreign entry: drop it and reload
        }

        String generation = cartCacheService.generation(userId); // before the database read
        Cart cart = cartRepository.findByUserId(userId).orElseGet(() -> cartRepository.save(new Cart(userId)));
        cartCacheService.cacheCartIfCurrent(userId, cartCacheSerializer.serialize(cart), generation);
        return cart;
    }

    /**
     * Checkout reads MySQL, never the cache: the rows it returns decide what is later removed from the cart.
     */
    public Cart getCartForCheckout() {
        Long userId = currentUserService.getCurrentUserId();
        return cartRepository.findByUserId(userId).orElseGet(() -> new Cart(userId));
    }

    /**
     * Write path: applies a change to the persisted cart while holding its row lock, then evicts the cache. Remote
     * calls belong before this, never inside it.
     */
    private Cart change(Consumer<Cart> change) {
        Long userId = currentUserService.getCurrentUserId();
        Cart saved = transactions.execute(status -> {
            cartRepository.insertIfAbsent(userId, LocalDateTime.now());
            Cart cart = cartRepository.findByUserIdForUpdate(userId).orElseThrow();
            cart.getItems().size(); // load under the lock; the caller reads them after the transaction
            change.accept(cart);
            cart.updated();
            return cartRepository.save(cart);
        });
        cartCacheService.removeCart(userId);
        return saved;
    }

    /** Unlocked look at the current row, for validation before the change. */
    private Optional<CartItem> currentItem(Long productId) {
        return cartRepository.findByUserId(currentUserService.getCurrentUserId())
                .flatMap(cart -> findItemByProductId(cart, productId));
    }

    private static ResourceNotFoundException notInCart(Long productId) {
        return new ResourceNotFoundException("Product not found in cart with id: " + productId);
    }

    /**
     * Finds a cart item by product id
     */
    private Optional<CartItem> findItemByProductId(Cart cart, Long productId) {
        return cart.getItems().stream().filter(item -> item.getProductId().equals(productId)).findFirst();
    }

    /**
     * Confirms the product exists in catalog-service before adding it to the cart
     */
    private void validateProductExists(Long productId) {
        catalogServiceClient.getProduct(productId);
    }

    /**
     * Adds a product to the cart or increases its quantity inside cart after stock
     * validation
     */
    public Cart addToCart(AddToCartRequest request) {
        Long productId = Objects.requireNonNull(request.productId());
        validateProductExists(productId);

        if (request.quantity() == null || request.quantity() < 1) {
            throw new ValidationException("Quantity must be at least 1");
        }

        int requestedQuantity = currentItem(productId).map(CartItem::getQuantity).orElse(0) + request.quantity();
        inventoryServiceClient.validateAvailableStock(productId, requestedQuantity);

        return change(cart -> findItemByProductId(cart, productId).ifPresentOrElse(
                item -> item.setQuantity(item.getQuantity() + request.quantity()),
                () -> cart.addItem(new CartItem(productId, request.quantity()))));
    }

    /**
     * Changes the quantity of an existing cart item after stock validation
     */
    public Cart updateCart(UpdateCartItemRequest request) {
        Long productId = Objects.requireNonNull(request.productId());
        validateProductExists(productId);

        if (request.quantity() == null || request.quantity() < 1) {
            throw new ValidationException("Quantity must be at least 1");
        }

        currentItem(productId).orElseThrow(() -> notInCart(productId));
        inventoryServiceClient.validateAvailableStock(productId, request.quantity());

        return change(cart -> findItemByProductId(cart, productId)
                .orElseThrow(() -> notInCart(productId))
                .replaceQuantity(request.quantity()));
    }

    /**
     * Removes one product from the current user's cart
     */
    public Cart removeFromCart(Long productId) {
        return change(cart -> cart.removeItem(findItemByProductId(cart, productId)
                .orElseThrow(() -> notInCart(productId))));
    }

    /**
     * Removes every item from the current user's cart
     */
    public Cart removeAllFromCart() {
        return change(Cart::clearCart);
    }

    /**
     * Calculates the cart total by fetching current product prices from
     * catalog-service
     */
    public BigDecimal calculateCartTotal() {
        Cart cart = getCart();
        return cart.getItems().stream()
                .map(item -> catalogServiceClient.getProduct(item.getProductId()).price()
                        .multiply(BigDecimal.valueOf(item.getQuantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
