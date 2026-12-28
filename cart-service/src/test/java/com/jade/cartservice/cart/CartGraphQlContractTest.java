package com.jade.cartservice.cart;

import static org.mockito.Mockito.when;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.graphql.GraphQlTest;
import org.springframework.graphql.test.tester.GraphQlTester;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

/** Real schema + real resolvers, CartService as a test double, synthetic data only. */
@GraphQlTest({ CartQuery.class, CartMutation.class })
class CartGraphQlContractTest {

    @Autowired GraphQlTester graphQl;
    @MockitoBean CartService cartService;

    @Test
    void cartExposesUserIdAndItemProductIdentity() {
        Cart cart = new Cart(42L);
        cart.setId(8L);
        CartItem item = new CartItem(9L, 3);
        ReflectionTestUtils.setField(item, "id", 100L);
        cart.addItem(item);
        when(cartService.getCart()).thenReturn(cart);

        graphQl.document("{ getCart { id userId updatedAt items { id productId quantity cart { id } } } }")
                .execute().errors().verify()
                .path("getCart.id").entity(String.class).isEqualTo("8")
                .path("getCart.userId").entity(String.class).isEqualTo("42")
                .path("getCart.items[0].id").entity(String.class).isEqualTo("100")
                .path("getCart.items[0].productId").entity(String.class).isEqualTo("9")
                .path("getCart.items[0].quantity").entity(Integer.class).isEqualTo(3)
                .path("getCart.items[0].cart.id").entity(String.class).isEqualTo("8");
    }

    @Test
    void cartServedFromRedisCacheSnapshotResolvesWithItemIdsAndTheStoredTimestamp() {
        Cart original = Cart.restored(8L, 42L, java.time.LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        original.restoreItem(CartItem.restored(100L, 9L, 3));
        Cart fromCache = com.jade.cartservice.redis.CartCacheSnapshot.from(original).toCart(42L).orElseThrow();
        when(cartService.getCart()).thenReturn(fromCache);

        graphQl.document("{ getCart { id userId updatedAt items { id productId quantity cart { id } } } }")
                .execute().errors().verify()
                .path("getCart.id").entity(String.class).isEqualTo("8")
                .path("getCart.updatedAt").entity(String.class).isEqualTo("2026-01-02T03:04:05")
                .path("getCart.items[0].id").entity(String.class).isEqualTo("100")
                .path("getCart.items[0].productId").entity(String.class).isEqualTo("9")
                .path("getCart.items[0].quantity").entity(Integer.class).isEqualTo(3)
                .path("getCart.items[0].cart.id").entity(String.class).isEqualTo("8");
    }

    @Test
    void removeFromCartBindsTheSchemaArgumentIdToTheProductId() {
        Cart cart = new Cart(42L);
        cart.setId(8L);
        when(cartService.removeFromCart(9L)).thenReturn(cart);
        graphQl.document("mutation { removeFromCart(id: \"9\") { id } }")
                .execute().errors().verify()
                .path("removeFromCart.id").entity(String.class).isEqualTo("8");
        org.mockito.Mockito.verify(cartService).removeFromCart(9L);
    }

    @Test
    void cartTotalResolves() {
        when(cartService.calculateCartTotal()).thenReturn(new BigDecimal("12.50"));
        graphQl.document("{ getCartTotal }").execute().errors().verify()
                .path("getCartTotal").entity(Double.class).isEqualTo(12.5);
    }
}
