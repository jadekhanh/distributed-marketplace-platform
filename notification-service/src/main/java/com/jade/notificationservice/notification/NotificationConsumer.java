package com.jade.notificationservice.notification;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.jade.marketplace.shared.kafka.KafkaEventKeys;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.InventoryReservationFailedEvent;
import com.jade.marketplace.shared.kafka.events.OrderCancelledEvent;
import com.jade.marketplace.shared.kafka.events.OrderConfirmedEvent;
import com.jade.marketplace.shared.kafka.events.OrderDeliveredEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;
import com.jade.marketplace.shared.kafka.events.OrderShippedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;
import com.jade.marketplace.shared.kafka.events.ReviewCreatedEvent;
import com.jade.notificationservice.kafka.idempotency.KafkaIdempotencyService;

/**
 * Kafka consumer that creates in-app notifications from marketplace events
 */
@Component
public class NotificationConsumer {

        private static final String GROUP_ORDER_PLACED = "notification-service-order-placed";
        private static final String GROUP_PAYMENT_PROCESSED = "notification-service-payment-processed";
        private static final String GROUP_ORDER_CONFIRMED = "notification-service-order-confirmed";
        private static final String GROUP_ORDER_SHIPPED = "notification-service-order-shipped";
        private static final String GROUP_ORDER_DELIVERED = "notification-service-order-delivered";
        private static final String GROUP_ORDER_CANCELLED = "notification-service-order-cancelled";
        private static final String GROUP_INVENTORY_FAILED = "notification-service-inventory-failed";
        private static final String GROUP_PAYMENT_FAILED = "notification-service-payment-failed";
        private static final String GROUP_REVIEW_ADDED = "notification-service-review-added";

        private final NotificationService notificationService;
        private final KafkaIdempotencyService idempotencyService;

        public NotificationConsumer(NotificationService notificationService,
                        KafkaIdempotencyService idempotencyService) {
                this.notificationService = notificationService;
                this.idempotencyService = idempotencyService;
        }

        /**
         * Notifies the buyer after an order is placed
         */
        @KafkaListener(topics = KafkaTopics.ORDER_PLACED, groupId = GROUP_ORDER_PLACED)
        public void handleOrderPlaced(OrderPlacedEvent event) {
                idempotencyService.runOnce(GROUP_ORDER_PLACED,
                                KafkaEventKeys.orderEvent(KafkaTopics.ORDER_PLACED, event.orderId()),
                                () -> notificationService.createNotificationForUser(
                                                event.buyerId(),
                                                NotificationType.ORDER_PLACED,
                                                "Your order #" + event.orderId()
                                                                + " was placed and is being processed."));
        }

        /**
         * Notifies the buyer after payment is processed successfully
         */
        @KafkaListener(topics = KafkaTopics.PAYMENT_PROCESSED, groupId = GROUP_PAYMENT_PROCESSED)
        public void handlePaymentProcessed(PaymentProcessedEvent event) {
                idempotencyService.runOnce(GROUP_PAYMENT_PROCESSED,
                                KafkaEventKeys.orderEvent(KafkaTopics.PAYMENT_PROCESSED, event.orderId()),
                                () -> notificationService.createNotificationForUser(
                                                event.buyerId(),
                                                NotificationType.PAYMENT_PROCESSED,
                                                "Payment for order #" + event.orderId()
                                                                + " was processed successfully."));
        }

        /**
         * Notifies the buyer after an order reaches CONFIRMED status
         */
        @KafkaListener(topics = KafkaTopics.ORDER_CONFIRMED, groupId = GROUP_ORDER_CONFIRMED)
        public void handleOrderConfirmed(OrderConfirmedEvent event) {
                idempotencyService.runOnce(GROUP_ORDER_CONFIRMED,
                                KafkaEventKeys.orderEvent(KafkaTopics.ORDER_CONFIRMED, event.orderId()),
                                () -> notificationService.createNotificationForUser(
                                                event.buyerId(),
                                                NotificationType.ORDER_CONFIRMED,
                                                "Your order #" + event.orderId() + " is confirmed."));
        }

        /**
         * Notifies the buyer after a seller marks an order as shipped
         */
        @KafkaListener(topics = KafkaTopics.ORDER_SHIPPED, groupId = GROUP_ORDER_SHIPPED)
        public void handleOrderShipped(OrderShippedEvent event) {
                idempotencyService.runOnce(GROUP_ORDER_SHIPPED,
                                KafkaEventKeys.orderEvent(KafkaTopics.ORDER_SHIPPED, event.orderId()),
                                () -> notificationService.createNotificationForUser(
                                                event.buyerId(),
                                                NotificationType.ORDER_SHIPPED,
                                                "Your order #" + event.orderId() + " has shipped."));
        }

        /**
         * Notifies the buyer after a seller marks an order as delivered
         */
        @KafkaListener(topics = KafkaTopics.ORDER_DELIVERED, groupId = GROUP_ORDER_DELIVERED)
        public void handleOrderDelivered(OrderDeliveredEvent event) {
                idempotencyService.runOnce(GROUP_ORDER_DELIVERED,
                                KafkaEventKeys.orderEvent(KafkaTopics.ORDER_DELIVERED, event.orderId()),
                                () -> notificationService.createNotificationForUser(
                                                event.buyerId(),
                                                NotificationType.ORDER_DELIVERED,
                                                "Your order #" + event.orderId() + " was delivered."));
        }

        /**
         * Notifies the buyer after an order is cancelled
         */
        @KafkaListener(topics = KafkaTopics.ORDER_CANCELLED, groupId = GROUP_ORDER_CANCELLED)
        public void handleOrderCancelled(OrderCancelledEvent event) {
                idempotencyService.runOnce(GROUP_ORDER_CANCELLED,
                                KafkaEventKeys.orderEvent(KafkaTopics.ORDER_CANCELLED, event.orderId()),
                                () -> notificationService.createNotificationForUser(
                                                event.userId(),
                                                NotificationType.ORDER_CANCELLED,
                                                "Your order #" + event.orderId() + " was cancelled."));
        }

        /**
         * Notifies the buyer when inventory reservation fails during checkout
         */
        @KafkaListener(topics = KafkaTopics.INVENTORY_RESERVATION_FAILED, groupId = GROUP_INVENTORY_FAILED)
        public void handleInventoryReservationFailed(InventoryReservationFailedEvent event) {
                idempotencyService.runOnce(GROUP_INVENTORY_FAILED,
                                KafkaEventKeys.orderEvent(KafkaTopics.INVENTORY_RESERVATION_FAILED, event.orderId()),
                                () -> notificationService.createNotificationForUser(
                                                event.buyerId(),
                                                NotificationType.ORDER_CANCELLED,
                                                "Order #" + event.orderId() + " could not be fulfilled: "
                                                                + event.reason()));
        }

        /**
         * Notifies the buyer when payment fails during checkout
         */
        @KafkaListener(topics = KafkaTopics.PAYMENT_FAILED, groupId = GROUP_PAYMENT_FAILED)
        public void handlePaymentFailed(PaymentFailedEvent event) {
                idempotencyService.runOnce(GROUP_PAYMENT_FAILED,
                                KafkaEventKeys.orderEvent(KafkaTopics.PAYMENT_FAILED, event.orderId()),
                                () -> notificationService.createNotificationForUser(
                                                event.buyerId(),
                                                NotificationType.ORDER_CANCELLED,
                                                "Payment for order #" + event.orderId() + " failed: "
                                                                + event.reason()));
        }

        /**
         * Notifies the seller when a buyer leaves a review on their product
         */
        @KafkaListener(topics = KafkaTopics.REVIEW_ADDED, groupId = GROUP_REVIEW_ADDED)
        public void handleReviewCreated(ReviewCreatedEvent event) {
                if (event.sellerUserId() == null) {
                        return;
                }
                idempotencyService.runOnce(GROUP_REVIEW_ADDED,
                                KafkaEventKeys.reviewEvent(KafkaTopics.REVIEW_ADDED, event.reviewId()),
                                () -> notificationService.createNotificationForUser(
                                                event.sellerUserId(),
                                                NotificationType.REVIEW_ADDED,
                                                "Your product \"" + event.productName() + "\" received a new "
                                                                + event.rating()
                                                                + "-star review."));
        }
}
