package com.jade.notificationservice.notification;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * A custom JPA repository for Notification entities
 * MySQL database access layer for Notification entities
 * 
 * Note:
 * Notification class = Java representation of "notifications" table
 * Notification repository = tool to search, delete, edit "notifications" table
 * in MySQL
 */
public interface NotificationRepository extends JpaRepository<Notification, Long> {

    /**
     * Finds all notifications for a user in descending order of created at
     * timestamp
     * 
     * Even though there's no implementation to this function, JPA knows that we're
     * looking for notifications by user id by reading method name
     */
    List<Notification> findByUserIdOrderByCreatedAtDesc(Long userId);

    /**
     * Finds all unread notifications for a user in descending order of created at
     * timestamp
     * 
     * Even though there's no implementation to this function, JPA knows that we're
     * looking for unread notifications by user id by reading method name
     */
    List<Notification> findByUserIdAndIsReadFalseOrderByCreatedAtDesc(Long userId);
}
