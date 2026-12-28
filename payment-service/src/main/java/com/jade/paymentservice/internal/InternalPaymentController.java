package com.jade.paymentservice.internal;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.jade.paymentservice.payment.Payment;
import com.jade.paymentservice.payment.PaymentRepository;
import com.jade.paymentservice.payment.PaymentStatus;

/**
 * REST controller — maps HTTP requests to Java methods and returns JSON
 * responses
 * This internal controller exposes payment lookups for order-service via
 * PaymentServiceClient when resolving payment details for orders
 */
@RestController
@RequestMapping("/internal/payments")
public class InternalPaymentController {

    private final PaymentRepository paymentRepository;

    public InternalPaymentController(PaymentRepository paymentRepository) {
        this.paymentRepository = paymentRepository;
    }

    /**
     * Returns all failed payments for admin visibility
     */
    @GetMapping("/failed")
    @PreAuthorize("hasAuthority('SERVICE_order-service') and hasRole('ADMIN')")
    public List<PaymentResponse> getFailedPayments() {
        return paymentRepository.findByStatusOrderByCreatedAtDesc(PaymentStatus.FAILED).stream()
                .map(this::toResponse)
                .toList();
    }

    /**
     * Returns a payment record by its primary id
     */
    @GetMapping("/{paymentId}")
    @PreAuthorize("hasAuthority('SERVICE_order-service')")
    public PaymentResponse getPayment(@PathVariable Long paymentId) {
        // toResponse = maps a Payment entity to JSON response shape
        return toResponse(findPayment(paymentId));
    }

    /**
     * Returns the payment linked to a specific order id
     */
    @GetMapping("/by-order/{orderId}")
    @PreAuthorize("hasAuthority('SERVICE_order-service')")
    public PaymentResponse getPaymentByOrder(@PathVariable Long orderId) {
        // find payment by order id
        Payment payment = paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Cannot find payment with order id: " + orderId));

        // toResponse = maps a Payment entity to JSON response shape
        return toResponse(payment);
    }

    /**
     * Loads a payment by id or throws 404 when not found
     */
    private Payment findPayment(Long paymentId) {
        // find payment by id
        return paymentRepository.findById(paymentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Cannot find payment with id: " + paymentId));
    }

    /**
     * Maps a Payment entity to the JSON response shape expected by clients
     */
    private PaymentResponse toResponse(Payment payment) {
        // maps a Payment entity to JSON response shape
        return new PaymentResponse(
                payment.getId(),
                payment.getOrderId(),
                payment.getTotalAmount(),
                payment.getStatus(),
                payment.getTransactionId(),
                payment.getRefundTransactionId(),
                payment.getCreatedAt(),
                payment.getCompletedAt(),
                payment.getFailedAt(),
                payment.getRefundedAt());
    }
}
