package com.jade.cartservice.kafka;

import java.time.LocalDateTime;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.jade.cartservice.cart.CartRepository;
import com.jade.cartservice.kafka.idempotency.KafkaIdempotencyService;
import com.jade.cartservice.redis.CartCacheService;
import com.jade.marketplace.shared.kafka.KafkaEventKeys;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.CheckoutCartLine;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;

/**
 * Takes the ordered quantities out of the buyer's cart once the order is committed (the event comes from the order's
 * outbox). The event names the cart rows checkout read; only those rows, unchanged since, lose the ordered quantity,
 * once per order. Events without that information (older history) change nothing.
 */
@Component
public class OrderPlacedConsumer {

    private static final String GROUP_ORDER_PLACED = "cart-service-order-placed";

    private final CartRepository cartRepository;
    private final CartCacheService cartCacheService;
    private final KafkaIdempotencyService idempotencyService;

    public OrderPlacedConsumer(CartRepository cartRepository, CartCacheService cartCacheService,
            KafkaIdempotencyService idempotencyService) {
        this.cartRepository = cartRepository;
        this.cartCacheService = cartCacheService;
        this.idempotencyService = idempotencyService;
    }

    @KafkaListener(topics = KafkaTopics.ORDER_PLACED, groupId = GROUP_ORDER_PLACED)
    public void handleOrderPlaced(OrderPlacedEvent event) {
        idempotencyService.runOnce(GROUP_ORDER_PLACED,
                KafkaEventKeys.orderEvent(KafkaTopics.ORDER_PLACED, event.orderId()),
                () -> removeOrdered(event));
    }

    private void removeOrdered(OrderPlacedEvent event) {
        if (event.cartLines() == null || event.cartLines().isEmpty()
                || cartRepository.findByUserIdForUpdate(event.buyerId()).isEmpty()) {
            return;
        }
        for (CheckoutCartLine line : event.cartLines()) {
            // reduce first: after a delete-first, a reduced row could match the delete condition
            if (cartRepository.reduceCheckedOut(event.buyerId(), line.cartItemId(), line.revision(),
                    line.quantity()) == 0) {
                cartRepository.deleteCheckedOut(event.buyerId(), line.cartItemId(), line.revision(), line.quantity());
            }
        }
        cartRepository.touch(event.buyerId(), LocalDateTime.now());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cartCacheService.removeCart(event.buyerId());
            }
        });
    }
}
