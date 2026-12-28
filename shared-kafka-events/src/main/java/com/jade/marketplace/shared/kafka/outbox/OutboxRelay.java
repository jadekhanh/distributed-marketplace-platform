package com.jade.marketplace.shared.kafka.outbox;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.persistence.EntityManager;

/**
 * Publishes committed outbox events, at least once.
 *
 * <p>Each event is claimed with a single compare-and-set update before it is sent, so concurrent relays (several
 * instances of a service) do not send it at the same time. A claim expires after the lease, which recovers events
 * whose relay died. No database lock or transaction is held while talking to Kafka. A crash between the broker
 * acknowledgement and {@code PUBLISHED} results in a second delivery with the same event id: consumers must be, and
 * are, idempotent. A failed send backs off exponentially and ends the batch; after {@code maxAttempts} the event is
 * parked as {@code FAILED}.
 */
public class OutboxRelay implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    /**
     * A FAILED event is tried once more every {@code failedRetryInterval}, at most {@code failedRetries} times, and
     * then stays FAILED for an operator. {@code overdueAfter} is when a still unpublished event is reported.
     */
    public record Settings(Duration pollInterval, int batchSize, Duration lease, int maxAttempts,
            Duration initialBackoff, Duration maxBackoff, Duration failedRetryInterval, int failedRetries,
            Duration overdueAfter) {

        public Settings(Duration pollInterval, int batchSize, Duration lease, int maxAttempts,
                Duration initialBackoff, Duration maxBackoff) {
            this(pollInterval, batchSize, lease, maxAttempts, initialBackoff, maxBackoff, Duration.ofMinutes(15), 0,
                    Duration.ofMinutes(5));
        }
    }

    /** Events that are parked, and events still unpublished after {@code overdueAfter}. */
    public record Backlog(long failed, long overdue) {
    }

    private static final String CLAIMABLE = " e.status = 'PENDING' and e.nextAttemptAt <= :now"
            + " and (e.claimedUntil is null or e.claimedUntil < :now)";

    private final EntityManager entityManager;
    private final TransactionTemplate transactions;
    private final OutboxSender sender;
    private final Settings settings;
    private final boolean scheduled;
    private final String owner = UUID.randomUUID().toString();
    private volatile ScheduledExecutorService executor;

    public OutboxRelay(EntityManager entityManager, PlatformTransactionManager transactionManager,
            OutboxSender sender, Settings settings, boolean scheduled) {
        this.entityManager = entityManager;
        this.transactions = new TransactionTemplate(transactionManager);
        this.sender = sender;
        this.settings = settings;
        this.scheduled = scheduled;
    }

    /** Publishes due events once; returns how many the broker acknowledged. */
    public int relayOnce() {
        requeueFailed();
        List<Long> due = transactions.execute(tx -> entityManager
                .createQuery("select e.id from OutboxEvent e where" + CLAIMABLE + " order by e.id", Long.class)
                .setParameter("now", OutboxStore.now())
                .setMaxResults(settings.batchSize())
                .getResultList());
        int published = 0;
        for (Long id : due) {
            OutboxEvent event = claim(id);
            if (event == null) {
                continue; // another relay has it
            }
            try {
                sender.send(event);
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                recordFailure(id, event, e);
                break; // the broker is probably unavailable; do not hammer it with the rest of the batch
            }
            markPublished(id);
            published++;
        }
        return published;
    }

    // next_attempt_at of a FAILED row is about when it was parked; attempts keeps counting, which bounds the retries
    private void requeueFailed() {
        if (settings.failedRetries() <= 0) {
            return;
        }
        LocalDateTime now = OutboxStore.now();
        transactions.executeWithoutResult(tx -> entityManager
                .createQuery("update OutboxEvent e set e.status = 'PENDING', e.nextAttemptAt = :now"
                        + " where e.status = 'FAILED' and e.nextAttemptAt <= :before and e.attempts < :limit")
                .setParameter("now", now)
                .setParameter("before", now.minus(settings.failedRetryInterval()))
                .setParameter("limit", settings.maxAttempts() + settings.failedRetries())
                .executeUpdate());
    }

    /** Counts what needs attention and logs it when there is any. */
    public Backlog reportBacklog() {
        Backlog backlog = transactions.execute(tx -> new Backlog(
                entityManager.createQuery("select count(e) from OutboxEvent e where e.status = 'FAILED'", Long.class)
                        .getSingleResult(),
                entityManager.createQuery("select count(e) from OutboxEvent e where e.status = 'PENDING'"
                        + " and e.createdAt < :before", Long.class)
                        .setParameter("before", OutboxStore.now().minus(settings.overdueAfter()))
                        .getSingleResult()));
        if (backlog.failed() > 0 || backlog.overdue() > 0) {
            log.warn("Outbox backlog: {} FAILED, {} unpublished for over {} s", backlog.failed(), backlog.overdue(),
                    settings.overdueAfter().toSeconds());
        }
        return backlog;
    }

    private OutboxEvent claim(Long id) {
        return transactions.execute(tx -> {
            LocalDateTime now = OutboxStore.now();
            int claimed = entityManager.createQuery("update OutboxEvent e set e.claimedBy = :owner,"
                    + " e.claimedUntil = :until where e.id = :id and" + CLAIMABLE)
                    .setParameter("owner", owner)
                    .setParameter("until", now.plus(settings.lease()))
                    .setParameter("id", id)
                    .setParameter("now", now)
                    .executeUpdate();
            return claimed == 1 ? entityManager.find(OutboxEvent.class, id) : null;
        });
    }

    private void markPublished(Long id) {
        transactions.executeWithoutResult(tx -> entityManager
                .createQuery("update OutboxEvent e set e.status = 'PUBLISHED', e.publishedAt = :now,"
                        + " e.claimedBy = null, e.claimedUntil = null where e.id = :id")
                .setParameter("now", OutboxStore.now())
                .setParameter("id", id)
                .executeUpdate());
    }

    private void recordFailure(Long id, OutboxEvent event, Exception failure) {
        int attempts = event.getAttempts() + 1;
        boolean givingUp = attempts >= settings.maxAttempts();
        Duration backoff = settings.initialBackoff().multipliedBy(1L << Math.min(attempts - 1, 20));
        if (backoff.compareTo(settings.maxBackoff()) > 0) {
            backoff = settings.maxBackoff();
        }
        LocalDateTime next = OutboxStore.now().plus(backoff);
        transactions.executeWithoutResult(tx -> entityManager
                .createQuery("update OutboxEvent e set e.attempts = :attempts, e.status = :status,"
                        + " e.nextAttemptAt = :next, e.claimedBy = null, e.claimedUntil = null"
                        + " where e.id = :id and e.claimedBy = :owner")
                .setParameter("attempts", attempts)
                .setParameter("status", givingUp ? OutboxEvent.FAILED : OutboxEvent.PENDING)
                .setParameter("next", next)
                .setParameter("id", id)
                .setParameter("owner", owner)
                .executeUpdate());
        if (givingUp) {
            log.error("Outbox event {} for topic {} parked as FAILED after {} attempts ({})", event.getEventId(),
                    event.getTopic(), attempts, failure.getClass().getSimpleName());
        } else {
            log.warn("Publishing outbox event {} to {} failed (attempt {}, {}); retrying in {} ms", event.getEventId(),
                    event.getTopic(), attempts, failure.getClass().getSimpleName(), backoff.toMillis());
        }
    }

    @Override
    public synchronized void start() {
        if (!scheduled || executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "outbox-relay"));
        long interval = settings.pollInterval().toMillis();
        executor.scheduleWithFixedDelay(() -> {
            try {
                relayOnce();
            } catch (RuntimeException e) {
                log.warn("Outbox relay pass failed ({})", e.getClass().getSimpleName());
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
        executor.scheduleWithFixedDelay(() -> {
            try {
                reportBacklog();
            } catch (RuntimeException e) {
                log.warn("Outbox backlog check failed ({})", e.getClass().getSimpleName());
            }
        }, 60, 60, TimeUnit.SECONDS);
    }

    @Override
    public synchronized void stop() {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(15, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        executor = null;
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }
}
