package com.jade.marketplace.shared.kafka.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

class TransientFailureRetryTest {

    @Test
    void infrastructureFailuresGetTheLongRetry_businessFailuresDoNot() {
        assertTrue(KafkaDlqListenerFactory.isTransient(new PessimisticLockingFailureException("deadlock")));
        assertTrue(KafkaDlqListenerFactory.isTransient(
                new RuntimeException("listener failed", new DataAccessResourceFailureException("database down"))));
        assertTrue(KafkaDlqListenerFactory.isTransient(new CannotCreateTransactionException("no connection")));
        assertFalse(KafkaDlqListenerFactory.isTransient(new IllegalStateException("bug")));
        assertFalse(KafkaDlqListenerFactory.isTransient(new DataIntegrityViolationException("constraint")));
    }
}
