package com.jade.marketplace.saga;

import static com.jade.marketplace.saga.SagaHarness.jdbc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;
import com.jade.marketplace.shared.kafka.outbox.KafkaOutboxSender;
import com.jade.marketplace.shared.kafka.outbox.OutboxEvent;
import com.jade.marketplace.shared.kafka.outbox.OutboxRelay;
import com.jade.marketplace.shared.kafka.outbox.OutboxSender;
import com.jade.marketplace.shared.kafka.outbox.OutboxStore;

import jakarta.persistence.EntityManagerFactory;

/** Publication guarantees of the outbox on real MySQL, with the send step under the test's control. */
class OutboxRelayMySqlIT {

    private static SagaHarness h;

    @BeforeAll
    static void start() {
        h = SagaHarness.start("--outbox.relay.enabled=false");
        h.stopListeners();
    }

    @AfterAll
    static void stop() {
        if (h != null) {
            h.close();
        }
    }

    @BeforeEach
    void emptyOutbox() {
        jdbc(h.order).update("DELETE FROM outbox_events");
    }

    @SuppressWarnings("unchecked")
    private static KafkaOutboxSender kafkaSender() {
        return new KafkaOutboxSender(h.order.getBean(KafkaTemplate.class), Duration.ofSeconds(10));
    }

    private static OutboxRelay relay(OutboxSender sender, int maxAttempts) {
        return new OutboxRelay(
                SharedEntityManagerCreator.createSharedEntityManager(h.order.getBean(EntityManagerFactory.class)),
                h.order.getBean(PlatformTransactionManager.class), sender,
                new OutboxRelay.Settings(Duration.ofSeconds(1), 50, Duration.ofSeconds(30), maxAttempts,
                        Duration.ofSeconds(30), Duration.ofMinutes(1)),
                false);
    }

    private static long append() {
        long orderId = SagaHarness.nextId();
        h.order.getBean(OutboxStore.class).append(KafkaTopics.ORDER_PLACED, orderId,
                new OrderPlacedEvent(orderId, 1L, java.math.BigDecimal.TEN, List.of()));
        return orderId;
    }

    private static String column(String column, long orderId) {
        return jdbc(h.order).queryForObject("SELECT CAST(" + column + " AS CHAR) FROM outbox_events WHERE message_key = ?",
                String.class, String.valueOf(orderId));
    }

    private static void makeDue() {
        jdbc(h.order).update("UPDATE outbox_events SET next_attempt_at = '2000-01-01',"
                + " claimed_until = IF(claimed_until IS NULL, NULL, '2000-01-01')");
    }

    @Test
    void rolledBackTransactionLeavesNoEvent_andOneOperationCannotEnqueueTwice() {
        new TransactionTemplate(h.order.getBean(PlatformTransactionManager.class)).executeWithoutResult(tx -> {
            append();
            tx.setRollbackOnly();
        });
        assertThat(jdbc(h.order).queryForObject("SELECT COUNT(*) FROM outbox_events", Integer.class)).isZero();

        long orderId = append();
        assertThatThrownBy(() -> h.order.getBean(OutboxStore.class).append(KafkaTopics.ORDER_PLACED, orderId,
                new OrderPlacedEvent(orderId, 1L, java.math.BigDecimal.TEN, List.of())))
                .hasStackTraceContaining("uk_outbox_events_dedup_key");
    }

    @Test
    void brokerFailureKeepsTheEventAndRetriesItAfterABackoffWithTheSameId() {
        long orderId = append();
        List<String> sentIds = new ArrayList<>();
        boolean[] brokerUp = { false };
        OutboxRelay relay = relay(event -> {
            sentIds.add(event.getEventId());
            if (!brokerUp[0]) {
                throw new org.apache.kafka.common.errors.TimeoutException("synthetic broker outage");
            }
            kafkaSender().send(event);
        }, 10);

        assertThat(relay.relayOnce()).isZero();
        assertThat(column("status", orderId)).isEqualTo("PENDING");
        assertThat(column("attempts", orderId)).isEqualTo("1");
        assertThat(relay.relayOnce()).as("backing off: not retried immediately").isZero();
        assertThat(sentIds).hasSize(1);

        brokerUp[0] = true;
        makeDue();
        assertThat(relay.relayOnce()).isEqualTo(1);
        assertThat(column("status", orderId)).isEqualTo("PUBLISHED");
        assertThat(sentIds).hasSize(2).containsOnly(column("event_id", orderId));
    }

    @Test
    void aParkedEventIsRetriedAfterTheCooldown_aLimitedNumberOfTimes() {
        long orderId = append();
        OutboxRelay parking = new OutboxRelay(
                SharedEntityManagerCreator.createSharedEntityManager(h.order.getBean(EntityManagerFactory.class)),
                h.order.getBean(PlatformTransactionManager.class), event -> {
                    throw new IllegalStateException("synthetic");
                }, new OutboxRelay.Settings(Duration.ofSeconds(1), 50, Duration.ofSeconds(30), 1,
                        Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofMinutes(10), 2, Duration.ZERO),
                false);

        parking.relayOnce();
        assertThat(column("status", orderId)).isEqualTo("FAILED");
        assertThat(parking.reportBacklog().failed()).isEqualTo(1);
        parking.relayOnce();
        assertThat(column("attempts", orderId)).as("cooling down").isEqualTo("1");

        for (int i = 0; i < 4; i++) {
            makeDue();
            parking.relayOnce();
        }
        assertThat(column("status", orderId)).isEqualTo("FAILED");
        assertThat(column("attempts", orderId)).as("1 attempt + 2 retries").isEqualTo("3");
    }

    @Test
    void aParkedEventIsPublishedOnceTheBrokerIsBack() {
        long orderId = append();
        jdbc(h.order).update("UPDATE outbox_events SET status = 'FAILED', attempts = 1, next_attempt_at = '2000-01-01'");
        List<String> sent = new java.util.ArrayList<>();
        OutboxRelay recovering = new OutboxRelay(
                SharedEntityManagerCreator.createSharedEntityManager(h.order.getBean(EntityManagerFactory.class)),
                h.order.getBean(PlatformTransactionManager.class), event -> sent.add(event.getEventId()),
                new OutboxRelay.Settings(Duration.ofSeconds(1), 50, Duration.ofSeconds(30), 1, Duration.ofSeconds(1),
                        Duration.ofSeconds(1), Duration.ofMinutes(10), 2, Duration.ofMinutes(5)),
                false);

        assertThat(recovering.relayOnce()).isEqualTo(1);
        assertThat(sent).containsExactly(column("event_id", orderId));
        assertThat(column("status", orderId)).isEqualTo("PUBLISHED");
    }

    @Test
    void attemptsAreBounded() {
        long orderId = append();
        OutboxRelay relay = relay(event -> {
            throw new IllegalStateException("synthetic");
        }, 3);
        for (int i = 0; i < 5; i++) {
            makeDue();
            relay.relayOnce();
        }
        assertThat(column("status", orderId)).isEqualTo("FAILED");
        assertThat(column("attempts", orderId)).isEqualTo("3");
    }

    @Test
    void crashAfterBrokerAcknowledgementRepublishesTheSameEventOnceTheClaimExpires() {
        long orderId = append();
        List<String> delivered = new ArrayList<>();
        OutboxSender send = event -> {
            kafkaSender().send(event);
            delivered.add(event.getEventId());
        };
        // the process dies after the acknowledgement: nothing marks the row, the claim stays
        OutboxRelay dying = relay(event -> {
            send.send(event);
            throw new AssertionError("synthetic crash");
        }, 10);
        assertThatThrownBy(dying::relayOnce).hasMessage("synthetic crash");
        assertThat(column("status", orderId)).isEqualTo("PENDING");

        OutboxRelay restarted = relay(send, 10);
        assertThat(restarted.relayOnce()).as("claim still leased").isZero();
        makeDue();
        assertThat(restarted.relayOnce()).isEqualTo(1);
        assertThat(column("status", orderId)).isEqualTo("PUBLISHED");
        assertThat(delivered).hasSize(2).containsOnly(column("event_id", orderId));
    }

    @Test
    void aClaimedEventIsNotSentByASecondRelay() throws Exception {
        append();
        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<OutboxEvent> second = new ArrayList<>();
        OutboxRelay first = relay(event -> {
            sending.countDown();
            release.await(30, TimeUnit.SECONDS);
        }, 10);
        CompletableFuture<Integer> inFlight = CompletableFuture.supplyAsync(first::relayOnce);
        try {
            assertThat(sending.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(relay(second::add, 10).relayOnce()).isZero();
        } finally {
            release.countDown();
        }
        assertThat(inFlight.get(30, TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(second).isEmpty();
    }
}
