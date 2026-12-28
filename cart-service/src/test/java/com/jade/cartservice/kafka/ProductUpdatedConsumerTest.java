package com.jade.cartservice.kafka;

import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.jade.cartservice.cart.Cart;
import com.jade.cartservice.cart.CartItem;
import com.jade.cartservice.cart.CartRepository;
import com.jade.cartservice.redis.CartCacheService;
import com.jade.marketplace.shared.kafka.events.ProductUpdatedEvent;

@DataJpaTest(properties = "spring.flyway.enabled=false")
@ActiveProfiles("test")
@Import(ProductUpdatedConsumer.class)
class ProductUpdatedConsumerTest {

    @MockitoBean CartCacheService cache;
    @Autowired CartRepository carts;
    @Autowired ProductUpdatedConsumer consumer;

    @Test
    void everyUpdateOfAProductInvalidatesAffectedCarts_notOnlyTheFirst() {
        Cart cart = new Cart(501L);
        cart.addItem(new CartItem(9L, 1));
        carts.saveAndFlush(cart);

        consumer.handleProductUpdated(new ProductUpdatedEvent(9L, "first", BigDecimal.ONE, 1, 1L));
        consumer.handleProductUpdated(new ProductUpdatedEvent(9L, "second", BigDecimal.TEN, 1, 1L));

        verify(cache, times(2)).removeCart(501L);
    }
}
