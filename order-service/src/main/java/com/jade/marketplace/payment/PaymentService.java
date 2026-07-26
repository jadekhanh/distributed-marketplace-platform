package com.jade.marketplace.payment;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.marketplace.client.PaymentDto;
import com.jade.marketplace.client.PaymentServiceClient;
import com.jade.marketplace.order.OrderService;

@Service
public class PaymentService {

    private final PaymentServiceClient paymentServiceClient;
    private final OrderService orderService;

    public PaymentService(PaymentServiceClient paymentServiceClient, OrderService orderService) {
        this.paymentServiceClient = paymentServiceClient;
        this.orderService = orderService;
    }

    /**
     * Returns a payment by id after verifying the current user owns the related
     * order
     */
    public PaymentDto findByIdForCurrentUser(@NonNull Long paymentId) {
        PaymentDto payment = paymentServiceClient.getPayment(paymentId);
        orderService.findByIdForCurrentUser(payment.orderId());
        return payment;
    }

    /**
     * Returns the payment for an order after verifying the current user owns that
     * order
     */
    public PaymentDto findByOrderIdForCurrentUser(@NonNull Long orderId) {
        orderService.findByIdForCurrentUser(orderId);
        return paymentServiceClient.getPaymentByOrderId(orderId);
    }

    /**
     * Returns all failed payments for admin visibility
     */
    public java.util.List<PaymentDto> findAllFailedForAdmin() {
        return paymentServiceClient.getFailedPayments();
    }
}
