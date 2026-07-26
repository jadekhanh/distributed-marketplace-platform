package com.jade.marketplace.payment;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import com.jade.marketplace.client.PaymentDto;

import jakarta.validation.Valid;

@Controller
public class PaymentQuery {

    private final PaymentService paymentService;

    public PaymentQuery(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @QueryMapping
    @PreAuthorize("isAuthenticated()")
    public PaymentDto payment(@Valid @Argument Long paymentId) {
        return paymentService.findByIdForCurrentUser(paymentId);
    }

    @QueryMapping
    @PreAuthorize("isAuthenticated()")
    public PaymentDto paymentByOrder(@Valid @Argument Long orderId) {
        return paymentService.findByOrderIdForCurrentUser(orderId);
    }

    @QueryMapping
    @PreAuthorize("hasRole('ADMIN')")
    public java.util.List<PaymentDto> failedPayments() {
        return paymentService.findAllFailedForAdmin();
    }
}
