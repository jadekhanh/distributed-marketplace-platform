package com.jade.notificationservice.notification;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jade.notificationservice.exception.ForbiddenException;
import com.jade.notificationservice.kafka.NotificationEventProducer;
import com.jade.notificationservice.security.AuthenticatedUser;
import com.jade.notificationservice.user.Role;

/** Notifications are private to their recipient. User 1 owns notification 300; user 2 is a stranger. */
class NotificationOwnershipTest {

    NotificationRepository repository = mock(NotificationRepository.class);
    NotificationService service = new NotificationService(repository, mock(NotificationEventProducer.class));
    Notification notification = new Notification(1L, NotificationType.values()[0], "synthetic");

    @BeforeEach
    void setUp() {
        when(repository.findById(300L)).thenReturn(Optional.of(notification));
        when(repository.save(any(Notification.class))).thenAnswer(i -> i.getArgument(0));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private void actingAs(long id) {
        var user = new AuthenticatedUser(id, "u" + id + "@example.test", List.of(Role.BUYER));
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
    }

    @Test
    void strangerCannotMarkSomeoneElsesNotificationAsRead() {
        actingAs(2L);
        assertThrows(ForbiddenException.class, () -> service.markAsRead(300L));
        assertFalse(notification.isRead());
        verify(repository, never()).save(any());
    }

    @Test
    void recipientCanMarkItAsRead() {
        actingAs(1L);
        assertTrue(service.markAsRead(300L).isRead());
    }

    @Test
    void listingIsScopedToTheCurrentUser() {
        actingAs(2L);
        when(repository.findByUserIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());
        assertTrue(service.findAllNotifications().isEmpty());
        verify(repository).findByUserIdOrderByCreatedAtDesc(2L);
        verify(repository, never()).findByUserIdOrderByCreatedAtDesc(1L);
    }
}
