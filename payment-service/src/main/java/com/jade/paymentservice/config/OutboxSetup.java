package com.jade.paymentservice.config;

import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import com.jade.marketplace.shared.kafka.outbox.OutboxConfiguration;

/** Transactional outbox. A separate configuration so that web-only test slices do not require JPA. */
@Configuration(proxyBeanMethods = false)
@EntityScan(basePackages = { "com.jade.paymentservice", "com.jade.marketplace.shared.kafka.outbox" })
@Import(OutboxConfiguration.class)
public class OutboxSetup {
}
