package com.jade.notificationservice.kafka;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.NotificationCreatedEvent;
import com.jade.notificationservice.notification.Notification;

@Component
public class NotificationEventProducer {

    private final KafkaTemplate<String, Object> kafkaTemplate;

    public NotificationEventProducer(KafkaTemplate<String, Object> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    public void publishNotificationCreated(Notification notification) {
        kafkaTemplate.send(KafkaTopics.NOTIFICATION_CREATED, new NotificationCreatedEvent(
                notification.getId(),
                notification.getUserId(),
                notification.getType().name(),
                notification.getMessage()));
    }
}
