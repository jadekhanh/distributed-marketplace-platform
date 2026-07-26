package com.jade.notificationservice.internal;

import com.jade.notificationservice.notification.NotificationType;

public record CreateNotificationRequest(Long userId, NotificationType type, String message) {
}
