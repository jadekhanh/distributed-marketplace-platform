package com.jade.marketplace.order;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Reports orders that have been in checkout longer than any healthy checkout takes. Detection only: it never changes
 * an order, because with the payment outcome unknown, cancelling or refunding could be wrong either way.
 */
public class StuckOrderMonitor {

    private static final Logger log = LoggerFactory.getLogger(StuckOrderMonitor.class);
    private static final int REPORT_LIMIT = 50;

    private final OrderRepository orders;
    private final Duration threshold;

    public StuckOrderMonitor(OrderRepository orders, Duration threshold) {
        this.orders = orders;
        this.threshold = threshold;
    }

    /** The oldest stuck orders, at most {@value #REPORT_LIMIT}. */
    public List<Order> findStuck() {
        return orders.findByStatusInAndCreatedAtBeforeOrderByCreatedAtAsc(
                List.of(OrderStatus.PENDING, OrderStatus.PROCESSING), LocalDateTime.now().minus(threshold),
                PageRequest.of(0, REPORT_LIMIT));
    }

    @Scheduled(initialDelayString = "${orders.stuck.scan-interval-ms:60000}",
            fixedDelayString = "${orders.stuck.scan-interval-ms:60000}")
    public void report() {
        List<Order> stuck = findStuck();
        for (Order order : stuck) {
            log.warn("Order {} stuck in {} for {} min; see README \"Stuck orders and failed events\"", order.getId(),
                    order.getStatus(), Duration.between(order.getCreatedAt(), LocalDateTime.now()).toMinutes());
        }
        if (stuck.size() == REPORT_LIMIT) {
            log.warn("At least {} orders are stuck; only the oldest are listed", REPORT_LIMIT);
        }
    }
}
