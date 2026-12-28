package com.jade.cartservice.cart;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.Optional;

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

    public CartService(CartRepository cartRepository, CurrentUserService currentUserService,
            CatalogServiceClient catalogServiceClient, InventoryServiceClient inventoryServiceClient,
            CartCacheService cartCacheService, CartCacheSerializer cartCacheSerializer) {
        this.cartRepository = cartRepository;
        this.currentUserService = currentUserService;
        this.catalogServiceClient = catalogServiceClient;
        this.inventoryServiceClient = inventoryServiceClient;
        this.cartCacheService = cartCacheService;
        this.cartCacheSerializer = cartCacheSerializer;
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

        Cart cart = cartRepository.findByUserId(userId).orElseGet(() -> cartRepository.save(new Cart(userId)));
        cartCacheService.cacheCart(userId, cartCacheSerializer.serialize(cart));
        return cart;
    }

    /**
     * Write path: always starts from the persisted cart (never from a cache snapshot), so saving it
     * updates the existing rows instead of re-inserting every item under a new id.
     */
    private Cart loadCartForUpdate() {
        Long userId = currentUserService.getCurrentUserId();
        // findByUserId fetches the items with an entity graph, so the detached result is fully loaded
        return cartRepository.findByUserId(userId).orElseGet(() -> cartRepository.save(new Cart(userId)));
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
        Cart cart = loadCartForUpdate();
        Long productId = Objects.requireNonNull(request.productId());
        validateProductExists(productId);

        if (request.quantity() == null || request.quantity() < 1) {
            throw new ValidationException("Quantity must be at least 1");
        }

        Optional<CartItem> cartItem = findItemByProductId(cart, productId);
        int requestedQuantity = cartItem.map(item -> item.getQuantity() + request.quantity())
                .orElse(request.quantity());

        inventoryServiceClient.validateAvailableStock(productId, requestedQuantity);

        if (cartItem.isPresent()) {
            cartItem.get().setQuantity(cartItem.get().getQuantity() + request.quantity());
        } else {
            cart.addItem(new CartItem(productId, request.quantity()));
        }

        cart.updated();
        Cart savedCart = cartRepository.save(cart);
        cartCacheService.removeCart(cart.getUserId());
        return savedCart;
    }

    /**
     * Changes the quantity of an existing cart item after stock validation
     */
    public Cart updateCart(UpdateCartItemRequest request) {
        Cart cart = loadCartForUpdate();
        Long productId = Objects.requireNonNull(request.productId());
        validateProductExists(productId);

        if (request.quantity() == null || request.quantity() < 1) {
            throw new ValidationException("Quantity must be at least 1");
        }

        CartItem cartItem = findItemByProductId(cart, productId).orElseThrow(
                () -> new ResourceNotFoundException("Product not found in cart with id: " + productId));

        inventoryServiceClient.validateAvailableStock(productId, request.quantity());
        cartItem.setQuantity(request.quantity());
        cart.updated();

        Cart savedCart = cartRepository.save(cart);
        cartCacheService.removeCart(cart.getUserId());
        return savedCart;
    }

    /**
     * Removes one product from the current user's cart
     */
    public Cart removeFromCart(Long productId) {
        Cart cart = loadCartForUpdate();
        CartItem cartItem = findItemByProductId(cart, productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found in cart with id: " + productId));

        cart.removeItem(cartItem);
        cart.updated();

        Cart savedCart = cartRepository.save(cart);
        cartCacheService.removeCart(cart.getUserId());
        return savedCart;
    }

    /**
     * Removes every item from the current user's cart
     */
    public Cart removeAllFromCart() {
        Cart cart = loadCartForUpdate();
        cart.clearCart();
        cart.updated();

        Cart savedCart = cartRepository.save(cart);
        cartCacheService.removeCart(cart.getUserId());
        return savedCart;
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
