package com.jade.marketplace.shared.kafka.outbox;

/** Delivers one outbox event. Returns only after the broker has acknowledged it; throws otherwise. */
public interface OutboxSender {

    void send(OutboxEvent event) throws Exception;
}
