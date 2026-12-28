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
@GraphQlTest(CartQuery.class)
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
    void cartServedFromRedisCacheSnapshotResolvesWithoutItemIds() {
        Cart original = new Cart(42L);
        original.setId(8L);
        CartItem item = new CartItem(9L, 3);
        ReflectionTestUtils.setField(item, "id", 100L);
        original.addItem(item);
        // exactly what the cache path returns: id and items rebuilt from the snapshot, item ids are not stored
        Cart fromCache = com.jade.cartservice.redis.CartCacheSnapshot.from(original).toCart(42L);
        when(cartService.getCart()).thenReturn(fromCache);

        graphQl.document("{ getCart { id userId items { id productId quantity } } }")
                .execute().errors().verify()
                .path("getCart.id").entity(String.class).isEqualTo("8")
                .path("getCart.items[0].id").valueIsNull()
                .path("getCart.items[0].productId").entity(String.class).isEqualTo("9")
                .path("getCart.items[0].quantity").entity(Integer.class).isEqualTo(3);
    }

    @Test
    void cartTotalResolves() {
        when(cartService.calculateCartTotal()).thenReturn(new BigDecimal("12.50"));
        graphQl.document("{ getCartTotal }").execute().errors().verify()
                .path("getCartTotal").entity(Double.class).isEqualTo(12.5);
    }
}
