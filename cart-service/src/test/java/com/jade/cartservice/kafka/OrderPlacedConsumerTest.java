package com.jade.cartservice.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jade.cartservice.cart.Cart;
import com.jade.cartservice.cart.CartItem;
import com.jade.cartservice.cart.CartRepository;
import com.jade.cartservice.kafka.idempotency.KafkaIdempotencyService;
import com.jade.cartservice.redis.CartCacheService;
import com.jade.marketplace.shared.kafka.events.CheckoutCartLine;
import com.jade.marketplace.shared.kafka.events.OrderLineItemEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;

@DataJpaTest(properties = { "spring.flyway.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:cart_order_placed;MODE=MySQL" })
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({ OrderPlacedConsumer.class, KafkaIdempotencyService.class })
class OrderPlacedConsumerTest {

    @MockitoBean CartCacheService cache;
    @Autowired CartRepository carts;
    @Autowired OrderPlacedConsumer consumer;

    @Test
    void removesOnlyTheOrderedQuantities_onceEvenWhenRedelivered() {
        Cart cart = new Cart(601L);
        cart.addItem(new CartItem(1L, 2)); // ordered completely
        cart.addItem(new CartItem(2L, 5)); // 2 ordered, 3 added after the checkout snapshot
        cart.addItem(new CartItem(3L, 1)); // added after the snapshot
        carts.saveAndFlush(cart);
        Cart other = new Cart(602L);
        other.addItem(new CartItem(1L, 2));
        carts.saveAndFlush(other);

        // what checkout read: the first two rows, 2 units of each (3 more were added to the second since)
        List<CartItem> rows = carts.findByUserId(601L).orElseThrow().getItems();
        OrderPlacedEvent event = new OrderPlacedEvent(77L, 601L, BigDecimal.TEN,
                List.of(new OrderLineItemEvent(1L, 2), new OrderLineItemEvent(2L, 2)),
                rows.stream().filter(row -> row.getProductId() < 3L)
                        .map(row -> new CheckoutCartLine(row.getId(), row.getProductId(), row.getRevision(), 2))
                        .toList());
        consumer.handleOrderPlaced(event);
        consumer.handleOrderPlaced(event);

        assertThat(carts.findByUserId(601L).orElseThrow().getItems())
                .extracting(CartItem::getProductId, CartItem::getQuantity)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(2L, 3),
                        org.assertj.core.groups.Tuple.tuple(3L, 1));
        assertThat(carts.findByUserId(602L).orElseThrow().getItems()).hasSize(1);
        verify(cache).removeCart(601L);
    }
}
