package com.jade.notificationservice.notification;

import java.util.List;

import org.springframework.lang.NonNull;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.jade.notificationservice.exception.ForbiddenException;
import com.jade.notificationservice.exception.ResourceNotFoundException;
import com.jade.notificationservice.kafka.NotificationEventProducer;
import com.jade.notificationservice.security.AuthenticatedUser;

import jakarta.transaction.Transactional;

@Service
public class NotificationService {

    private final NotificationRepository notificationRepository;
    private final NotificationEventProducer notificationEventProducer;

    public NotificationService(NotificationRepository notificationRepository,
            NotificationEventProducer notificationEventProducer) {
        this.notificationRepository = notificationRepository;
        this.notificationEventProducer = notificationEventProducer;
    }

    /**
     * Creates an in-app notification for a user
     */
    public Notification createNotificationForUser(@NonNull Long userId, NotificationType type, String message) {
        Notification saved = notificationRepository.save(new Notification(userId, type, message));
        notificationEventProducer.publishNotificationCreated(saved);
        return saved;
    }

    /**
     * Returns all notifications for the currently logged-in user
     */
    public List<Notification> findAllNotifications() {
        return notificationRepository.findByUserIdOrderByCreatedAtDesc(currentUserId());
    }

    /**
     * Returns unread notifications for the currently logged-in user
     */
    public List<Notification> findAllUnreadNotifications() {
        return notificationRepository.findByUserIdAndIsReadFalseOrderByCreatedAtDesc(currentUserId());
    }

    /**
     * Marks one notification as read if it belongs to the current user
     */
    @Transactional
    public Notification markAsRead(@NonNull Long notificationId) {
        Notification notification = notificationRepository.findById(notificationId).orElseThrow(
                () -> new ResourceNotFoundException("Cannot find notification by its id: " + notificationId));

        if (!currentUserId().equals(notification.getUserId())) {
            throw new ForbiddenException("User does not have permission to modify this notification");
        }

        notification.markAsRead();
        return notificationRepository.save(notification);
    }

    /**
     * Marks every unread notification as read for the current user
     */
    @Transactional
    public boolean markAllAsRead() {
        for (Notification notification : notificationRepository
                .findByUserIdAndIsReadFalseOrderByCreatedAtDesc(currentUserId())) {
            notification.markAsRead();
            notificationRepository.save(notification);
        }
        return true;
    }

    /**
     * Reads the logged-in user id from Spring Security
     */
    private Long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return ((AuthenticatedUser) authentication.getPrincipal()).getId();
    }
}
