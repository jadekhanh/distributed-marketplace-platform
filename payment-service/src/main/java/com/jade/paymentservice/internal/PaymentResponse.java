package com.jade.paymentservice.internal;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import com.jade.paymentservice.payment.PaymentStatus;

public record PaymentResponse(
                Long id,
                Long orderId,
                BigDecimal totalAmount,
                PaymentStatus status,
                String transactionId,
                String refundTransactionId,
                LocalDateTime createdAt,
                LocalDateTime completedAt,
                LocalDateTime failedAt,
                LocalDateTime refundedAt) {
}
