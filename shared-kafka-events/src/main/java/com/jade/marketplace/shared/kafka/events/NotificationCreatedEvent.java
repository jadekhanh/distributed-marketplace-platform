package com.jade.marketplace.shared.kafka.events;

public record NotificationCreatedEvent(
                Long notificationId,
                Long userId,
                String type,
                String message) {
}
