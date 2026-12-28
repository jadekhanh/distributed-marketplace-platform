package com.jade.marketplace.config;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import com.jade.marketplace.order.OrderRepository;
import com.jade.marketplace.order.StuckOrderMonitor;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import com.jade.marketplace.shared.kafka.outbox.OutboxConfiguration;

/** Transactional outbox. A separate configuration so that web-only test slices do not require JPA. */
@EnableScheduling
@Configuration(proxyBeanMethods = false)
@Import(OutboxConfiguration.class)
public class OutboxSetup {

    @Bean
    StuckOrderMonitor stuckOrderMonitor(OrderRepository orders,
            @Value("${orders.stuck.threshold-ms:900000}") long thresholdMs) {
        return new StuckOrderMonitor(orders, Duration.ofMillis(thresholdMs));
    }
}
