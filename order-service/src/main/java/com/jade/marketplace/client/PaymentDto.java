package com.jade.marketplace.client;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record PaymentDto(
                Long id,
                Long orderId,
                BigDecimal totalAmount,
                String status,
                String transactionId,
                String refundTransactionId,
                LocalDateTime createdAt,
                LocalDateTime completedAt,
                LocalDateTime failedAt,
                LocalDateTime refundedAt) {
}
