package com.jade.catalogservice.kafka;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import com.jade.catalogservice.product.Product;
import com.jade.marketplace.shared.kafka.KafkaTopics;
import com.jade.marketplace.shared.kafka.events.ProductUpdatedEvent;

@Component
public class ProductEventProducer {

    private final KafkaTemplate<String, Object> kafkaTemplate;

    public ProductEventProducer(KafkaTemplate<String, Object> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    public void publishProductUpdated(Product product) {
        kafkaTemplate.send(KafkaTopics.PRODUCT_UPDATED, new ProductUpdatedEvent(
                product.getId(),
                product.getName(),
                product.getPrice(),
                product.getQuantity(),
                product.getSellerId()));
    }
}
