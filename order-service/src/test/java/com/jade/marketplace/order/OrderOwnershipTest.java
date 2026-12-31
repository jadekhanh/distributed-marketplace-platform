package com.jade.marketplace.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;

import com.jade.marketplace.client.CartServiceClient;
import com.jade.marketplace.client.InventoryServiceClient;
import com.jade.marketplace.client.NotificationServiceClient;
import com.jade.marketplace.client.PaymentDto;
import com.jade.marketplace.client.PaymentServiceClient;
import com.jade.marketplace.client.SellerProfileDto;
import com.jade.marketplace.client.SellerServiceClient;
import com.jade.marketplace.exception.ResourceNotFoundException;
import com.jade.marketplace.kafka.producer.OrderEventProducer;
import com.jade.marketplace.payment.PaymentService;
import com.jade.marketplace.security.AuthenticatedUser;
import com.jade.marketplace.shipping.ShippingAddressService;
import com.jade.marketplace.user.Role;
import com.jade.marketplace.user.UserService;

/**
 * Order and payment ownership with synthetic users: buyer 1 owns order 100, buyer 2 is a stranger,
 * seller profile 5 sells an item in it, seller profile 6 does not.
 */
class OrderOwnershipTest {

    OrderRepository orderRepository = mock(OrderRepository.class);
    UserService userService = mock(UserService.class);
    SellerServiceClient sellerClient = mock(SellerServiceClient.class);
    OrderEventProducer producer = mock(OrderEventProducer.class);
    PaymentServiceClient paymentClient = mock(PaymentServiceClient.class);
    OrderService orderService;
    PaymentService paymentService;
    Order order;

    @BeforeEach
    void setUp() {
        orderService = new OrderService(mock(com.jade.marketplace.order.idempotency.CheckoutRequestRepository.class), orderRepository,
                mock(OrderFulfillmentRepository.class), mock(CartServiceClient.class), userService, sellerClient,
                mock(ShippingAddressService.class), mock(NotificationServiceClient.class), producer,
                mock(InventoryServiceClient.class), mock(org.springframework.transaction.PlatformTransactionManager.class));
        paymentService = new PaymentService(paymentClient, orderService);
        order = new Order(1L, new BigDecimal("10.00"));
        order.addItem(new OrderItem(30L, "Synthetic Plush", 5L, 1, new BigDecimal("10.00")));
        when(orderRepository.findById(100L)).thenReturn(Optional.of(order));
        when(orderRepository.findWithDetailsById(100L)).thenReturn(Optional.of(order)); // API reads
        when(orderRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(order)); // status changes lock the row
        when(orderRepository.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));
    }

    private void actingAs(long id, Role... roles) {
        when(userService.getCurrentUser()).thenReturn(new AuthenticatedUser(id, "u" + id + "@example.test", List.of(roles)));
    }

    // ---- reading orders ----

    @Test
    void buyerReadsOwnOrder() {
        actingAs(1L, Role.BUYER);
        assertSame(order, orderService.findByIdForCurrentUser(100L));
    }

    @Test
    void otherBuyerCannotReadSomeoneElsesOrder() {
        actingAs(2L, Role.BUYER);
        assertThrows(ResourceNotFoundException.class, () -> orderService.findByIdForCurrentUser(100L));
    }

    @Test
    void sellerWhoIsNotTheBuyerCannotReadItThroughTheBuyerQuery() {
        actingAs(9L, Role.SELLER);
        assertThrows(ResourceNotFoundException.class, () -> orderService.findByIdForCurrentUser(100L));
    }

    @Test
    void adminReadsAnyOrder() {
        actingAs(99L, Role.ADMIN);
        assertSame(order, orderService.findByIdForCurrentUser(100L));
    }

    @Test
    void buyerListsOnlyOwnOrders() {
        actingAs(2L, Role.BUYER);
        when(orderRepository.findByBuyerIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());
        assertEquals(List.of(), orderService.findAllOrders());
        verify(orderRepository, never()).findAll(any(Sort.class));
    }

    @Test
    void adminListsEveryOrder() {
        actingAs(99L, Role.ADMIN);
        when(orderRepository.findAll(any(Sort.class))).thenReturn(List.of(order));
        assertEquals(List.of(order), orderService.findAllOrders());
    }

    // ---- cancelling ----

    @Test
    void otherBuyerCannotCancelAndNothingIsPublished() {
        actingAs(2L, Role.BUYER);
        assertThrows(ResourceNotFoundException.class, () -> orderService.cancelOrder(100L));
        assertEquals(OrderStatus.PENDING, order.getStatus());
        verify(orderRepository, never()).save(any());
        verifyNoInteractions(producer);
    }

    @Test
    void ownerCanCancel() {
        actingAs(1L, Role.BUYER);
        assertEquals(OrderStatus.CANCELLED, orderService.cancelOrder(100L).getStatus());
    }

    // ---- seller transitions ----

    @Test
    void sellerWithoutItemsInTheOrderCannotShipOrDeliver() {
        order.setStatus(OrderStatus.CONFIRMED);
        actingAs(60L, Role.SELLER);
        when(sellerClient.getMySellerProfile()).thenReturn(new SellerProfileDto(6L, 60L, "Other", true));

        assertThrows(ResourceNotFoundException.class, () -> orderService.markOrderShipped(100L));
        order.setStatus(OrderStatus.SHIPPED);
        assertThrows(ResourceNotFoundException.class, () -> orderService.markOrderDelivered(100L));

        assertEquals(OrderStatus.SHIPPED, order.getStatus());
        verify(orderRepository, never()).save(any());
        verifyNoInteractions(producer);
    }

    @Test
    void sellerWithItemsInTheOrderCanShip() {
        order.setStatus(OrderStatus.CONFIRMED);
        actingAs(50L, Role.SELLER);
        when(sellerClient.getMySellerProfile()).thenReturn(new SellerProfileDto(5L, 50L, "Owner", true));
        assertEquals(OrderStatus.SHIPPED, orderService.markOrderShipped(100L).status());
    }

    /** Closing or deactivating a store stops new sales only: its existing orders stay the owner's to fulfil. */
    @Test
    void aSuspendedSellerCanStillShipAndDeliverTheirOwnOrder() {
        order.setStatus(OrderStatus.CONFIRMED);
        actingAs(50L, Role.SELLER);
        when(sellerClient.getMySellerProfile()).thenReturn(new SellerProfileDto(5L, 50L, "Owner", false));

        assertEquals(OrderStatus.SHIPPED, orderService.markOrderShipped(100L).status());
        assertEquals(OrderStatus.DELIVERED, orderService.markOrderDelivered(100L).status());
    }

    // ---- payments reached through the order service ----

    private PaymentDto payment() {
        return new PaymentDto(500L, 100L, new BigDecimal("10.00"), "COMPLETED", "txn-synthetic", null,
                LocalDateTime.now(), LocalDateTime.now(), null, null);
    }

    @Test
    void strangerCannotReadAnotherBuyersPaymentById() {
        actingAs(2L, Role.BUYER);
        when(paymentClient.getPayment(500L)).thenReturn(payment());
        assertThrows(ResourceNotFoundException.class, () -> paymentService.findByIdForCurrentUser(500L));
    }

    @Test
    void strangerCannotReadAnotherBuyersPaymentByOrder() {
        actingAs(2L, Role.BUYER);
        assertThrows(ResourceNotFoundException.class, () -> paymentService.findByOrderIdForCurrentUser(100L));
        verifyNoInteractions(paymentClient); // the payment is not even requested for a non-owner
    }

    @Test
    void ownerAndAdminReadThePayment() {
        when(paymentClient.getPayment(500L)).thenReturn(payment());
        actingAs(1L, Role.BUYER);
        assertEquals(500L, paymentService.findByIdForCurrentUser(500L).id());
        actingAs(99L, Role.ADMIN);
        assertEquals(500L, paymentService.findByIdForCurrentUser(500L).id());
    }
}
