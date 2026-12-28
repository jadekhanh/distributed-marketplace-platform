package com.jade.notificationservice.internal;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.jade.notificationservice.notification.NotificationService;

/**
 * REST controller — maps HTTP requests to Java methods and returns JSON
 * responses
 * This internal controller lets order-service create user notifications after
 * checkout events via NotificationServiceClient
 */
@RestController
@RequestMapping("/internal/notifications")
public class InternalNotificationController {

    private final NotificationService notificationService;

    public InternalNotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    /**
     * Creates a notification for a user after an order is placed or updated
     */
    @PostMapping
    @PreAuthorize("hasAuthority('SERVICE_order-service')")
    @ResponseStatus(HttpStatus.CREATED)
    public void createNotification(@RequestBody CreateNotificationRequest request) {
        notificationService.createNotificationForUser(
                request.userId(), request.type(), request.message());
    }
}
