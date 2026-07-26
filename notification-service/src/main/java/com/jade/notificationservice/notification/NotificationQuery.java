package com.jade.notificationservice.notification;

import java.util.List;

import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

/**
 * GraphQL for query notification data
 */
@Controller
public class NotificationQuery {

    private final NotificationService notificationService;

    /**
     * Constructor
     */
    public NotificationQuery(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    /**
     * Returns all notifications belonging to the current user
     */
    @QueryMapping
    @PreAuthorize("isAuthenticated()")
    public List<Notification> findAllNotifications() {
        return notificationService.findAllNotifications();
    }

    /**
     * Returns all unread notifications belonging to the current user
     */
    @QueryMapping
    @PreAuthorize("isAuthenticated()")
    public List<Notification> findAllUnreadNotifications() {
        return notificationService.findAllUnreadNotifications();
    }
}
