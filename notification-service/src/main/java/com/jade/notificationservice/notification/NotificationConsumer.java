package com.jade.notificationservice.notification;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.InventoryReservationFailedEvent;
import com.jade.marketplace.shared.kafka.events.OrderCancelledEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentFailedEvent;
import com.jade.marketplace.shared.kafka.events.PaymentProcessedEvent;
import com.jade.marketplace.shared.kafka.events.ReviewCreatedEvent;

/**
 * Kafka consumer — listens for marketplace events and creates user
 * notifications when they arrive
 * Spring Kafka calls these methods automatically via KafkaListener
 * No service invokes this class directly
 *
 * Flow: other services publish events to Kafka (order placed, payment result,
 * review added, etc.) -> this consumer receives the event ->
 * NotificationService.createNotificationForUser() creates a notification for
 * the buyer or seller
 */
@Component
public class NotificationConsumer {

    private final NotificationService notificationService;

    public NotificationConsumer(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    /**
     * Called when order-service publishes ORDER_PLACED after checkout
     */
    @KafkaListener(topics = KafkaTopics.ORDER_PLACED, groupId = "notification-service-order-placed")
    public void handleOrderPlaced(OrderPlacedEvent event) {
        notificationService.createNotificationForUser(
                event.buyerId(),
                NotificationType.ORDER_PLACED,
                "Your order #" + event.orderId() + " was placed and is being processed.");
    }

    /**
     * Called when payment-service publishes PAYMENT_PROCESSED after a successful
     * charge
     */
    @KafkaListener(topics = KafkaTopics.PAYMENT_PROCESSED, groupId = "notification-service-payment-processed")
    public void handlePaymentProcessed(PaymentProcessedEvent event) {
        notificationService.createNotificationForUser(
                event.buyerId(),
                NotificationType.PAYMENT_PROCESSED,
                "Payment for order #" + event.orderId() + " was processed successfully.");
    }

    /**
     * Called when order-service publishes ORDER_CANCELLED after a buyer cancels
     */
    @KafkaListener(topics = KafkaTopics.ORDER_CANCELLED, groupId = "notification-service-order-cancelled")
    public void handleOrderCancelled(OrderCancelledEvent event) {
        notificationService.createNotificationForUser(
                event.userId(),
                NotificationType.ORDER_CANCELLED,
                "Your order #" + event.orderId() + " was cancelled.");
    }

    /**
     * Called when inventory-service publishes INVENTORY_RESERVATION_FAILED during
     * checkout
     */
    @KafkaListener(topics = KafkaTopics.INVENTORY_RESERVATION_FAILED, groupId = "notification-service-inventory-failed")
    public void handleInventoryReservationFailed(InventoryReservationFailedEvent event) {
        notificationService.createNotificationForUser(
                event.buyerId(),
                NotificationType.ORDER_CANCELLED,
                "Order #" + event.orderId() + " could not be fulfilled: " + event.reason());
    }

    /**
     * Called when payment-service publishes PAYMENT_FAILED during checkout
     */
    @KafkaListener(topics = KafkaTopics.PAYMENT_FAILED, groupId = "notification-service-payment-failed")
    public void handlePaymentFailed(PaymentFailedEvent event) {
        notificationService.createNotificationForUser(
                event.buyerId(),
                NotificationType.ORDER_CANCELLED,
                "Payment for order #" + event.orderId() + " failed: " + event.reason());
    }

    /**
     * Called when review-service publishes REVIEW_ADDED after a buyer leaves a
     * review
     */
    @KafkaListener(topics = KafkaTopics.REVIEW_ADDED, groupId = "notification-service-review-added")
    public void handleReviewCreated(ReviewCreatedEvent event) {
        if (event.sellerUserId() == null) {
            return;
        }
        notificationService.createNotificationForUser(
                event.sellerUserId(),
                NotificationType.REVIEW_ADDED,
                "Your product \"" + event.productName() + "\" received a new " + event.rating() + "-star review.");
    }
}
