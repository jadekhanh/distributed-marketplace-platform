package com.jade.marketplace.shared.kafka.events;

public record ReviewCreatedEvent(

                Long reviewId,

                Long productId,

                Long userId,

                Long sellerUserId,

                String productName,

                Integer rating

) {
}
