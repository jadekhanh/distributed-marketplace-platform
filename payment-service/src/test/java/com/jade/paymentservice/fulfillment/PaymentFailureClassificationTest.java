package com.jade.paymentservice.fulfillment;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;
import com.jade.paymentservice.kafka.PaymentEventProducer;
import com.jade.paymentservice.payment.OrderPaymentState;
import com.jade.paymentservice.payment.OrderPaymentStateRepository;
import com.jade.paymentservice.payment.PaymentProvider;
import com.jade.paymentservice.payment.PaymentRepository;

class PaymentFailureClassificationTest {

    @Test
    void anInfrastructureErrorIsNotRecordedAsADeclinedPayment() {
        PaymentRepository payments = mock(PaymentRepository.class);
        OrderPaymentStateRepository states = mock(OrderPaymentStateRepository.class);
        PaymentProvider provider = mock(PaymentProvider.class);
        PaymentEventProducer producer = mock(PaymentEventProducer.class);
        when(states.findForUpdate(1L)).thenReturn(Optional.of(mock(OrderPaymentState.class)));
        when(provider.charge(any(), any())).thenThrow(new DataAccessResourceFailureException("synthetic outage"));

        var service = new PaymentFulfillmentService(payments, states, provider, producer);
        assertThrows(DataAccessResourceFailureException.class,
                () -> service.processPaymentForOrder(new InventoryReservedEvent(1L, 2L, BigDecimal.TEN)));

        verify(payments, never()).save(any());
        verify(producer, never()).publishPaymentFailed(any());
        verify(producer, never()).publishPaymentProcessed(any());
    }
}
