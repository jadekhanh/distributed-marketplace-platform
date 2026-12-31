package com.jade.marketplace.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.jade.marketplace.client.CartDto;
import com.jade.marketplace.client.CartItemDto;
import com.jade.marketplace.client.CartServiceClient;
import com.jade.marketplace.client.InventoryServiceClient;
import com.jade.marketplace.client.NotificationServiceClient;
import com.jade.marketplace.client.SellerProfileDto;
import com.jade.marketplace.client.SellerServiceClient;
import com.jade.marketplace.kafka.producer.OrderEventProducer;
import com.jade.marketplace.order.idempotency.CheckoutRequestRepository;
import com.jade.marketplace.security.AuthenticatedUser;
import com.jade.marketplace.shipping.PlaceOrderRequest;
import com.jade.marketplace.shipping.ShippingAddressService;
import com.jade.marketplace.user.Role;
import com.jade.marketplace.user.UserService;

/** No remote call is made while a database transaction is open. */
class OrderTransactionBoundaryTest {

    private int open;
    private final List<String> remoteCalls = new ArrayList<>();

    private final PlatformTransactionManager transactions = new PlatformTransactionManager() {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            open++;
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
            open--;
        }

        @Override
        public void rollback(TransactionStatus status) {
            open--;
        }
    };

    private final CheckoutRequestRepository requests = mock(CheckoutRequestRepository.class);
    private final CartServiceClient cart = mock(CartServiceClient.class);
    private final InventoryServiceClient inventory = mock(InventoryServiceClient.class);
    private final SellerServiceClient seller = mock(SellerServiceClient.class);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final UserService users = mock(UserService.class);
    private final OrderService service = new OrderService(requests, orders, mock(OrderFulfillmentRepository.class), cart, users, seller,
            mock(ShippingAddressService.class), mock(NotificationServiceClient.class),
            mock(OrderEventProducer.class), inventory, transactions);

    @BeforeEach
    void buyer() {
        when(users.getCurrentUser()).thenReturn(new AuthenticatedUser(1L, "b@example.test", List.of(Role.BUYER)));
        when(requests.findById(any())).thenReturn(Optional.empty());
    }

    private void record(String call) {
        remoteCalls.add(call + " in " + open);
    }

    @Test
    void cartAndStockAreReadWithNoTransactionOpen() {
        when(cart.getMyCart()).thenAnswer(i -> {
            record("cart");
            return new CartDto(List.of(new CartItemDto(30L, "Synthetic", 1, BigDecimal.TEN, 5L, 1L, 0L)),
                    BigDecimal.TEN);
        });
        doAnswer(i -> {
            record("stock");
            throw new IllegalStateException("synthetic stock failure");
        }).when(inventory).validateAvailableStock(30L, 1);

        assertThatThrownBy(() -> service.placeOrder(
                new PlaceOrderRequest("R", "S", "C", "ST", "0", "X", "0", false), "boundary-1"))
                .hasMessage("synthetic stock failure");

        assertThat(remoteCalls).containsExactly("cart in 0", "stock in 0");
        assertThat(open).isZero();
        verify(requests, never()).claim(anyLong(), any(), any(), any());
        verify(orders, never()).save(any());
    }

    @Test
    void sellerIsLookedUpBeforeTheOrderIsLocked() {
        when(seller.getMySellerProfile()).thenAnswer(i -> {
            record("seller");
            return mock(SellerProfileDto.class);
        });
        when(orders.findByIdForUpdate(100L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.markOrderShipped(100L)).hasMessageContaining("Cannot find order");
        assertThatThrownBy(() -> service.markOrderDelivered(100L)).hasMessageContaining("Cannot find order");

        assertThat(remoteCalls).containsExactly("seller in 0", "seller in 0");
    }

    @Test
    void locksAreReleasedAndForgotten() {
        KeyedLocks locks = new KeyedLocks();
        assertThat(locks.withLock("a", () -> locks.withLock("a", () -> "nested"))).isEqualTo("nested");
        assertThatThrownBy(() -> locks.withLock("b", () -> {
            throw new IllegalStateException("x");
        })).hasMessage("x");
        assertThat(locks.size()).isZero();
    }
}
