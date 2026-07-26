package com.jade.marketplace.order;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

import org.springframework.data.domain.Sort;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.marketplace.client.CartDto;
import com.jade.marketplace.client.CartItemDto;
import com.jade.marketplace.client.CartServiceClient;
import com.jade.marketplace.client.InventoryServiceClient;
import com.jade.marketplace.client.NotificationServiceClient;
import com.jade.marketplace.client.SellerProfileDto;
import com.jade.marketplace.client.SellerServiceClient;
import com.jade.marketplace.exception.ForbiddenException;
import com.jade.marketplace.exception.OrderProcessingException;
import com.jade.marketplace.exception.ResourceNotFoundException;
import com.jade.marketplace.exception.ValidationException;
import com.jade.marketplace.kafka.producer.OrderEventProducer;
import com.jade.marketplace.security.AuthenticatedUser;
import com.jade.marketplace.shared.kafka.events.OrderCancelledEvent;
import com.jade.marketplace.shared.kafka.events.OrderDeliveredEvent;
import com.jade.marketplace.shared.kafka.events.OrderLineItemEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;
import com.jade.marketplace.shared.kafka.events.OrderShippedEvent;
import com.jade.marketplace.shipping.PlaceOrderRequest;
import com.jade.marketplace.shipping.ShippingAddress;
import com.jade.marketplace.shipping.ShippingAddressService;
import com.jade.marketplace.user.Role;
import com.jade.marketplace.user.UserService;

import jakarta.transaction.Transactional;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final CartServiceClient cartServiceClient;
    private final UserService userService;
    private final SellerServiceClient sellerServiceClient;
    private final ShippingAddressService shippingAddressService;
    private final OrderEventProducer orderEventProducer;
    private final InventoryServiceClient inventoryServiceClient;

    public OrderService(
            OrderRepository orderRepository,
            CartServiceClient cartServiceClient,
            UserService userService,
            SellerServiceClient sellerServiceClient,
            ShippingAddressService shippingAddressService,
            NotificationServiceClient notificationServiceClient,
            OrderEventProducer orderEventProducer,
            InventoryServiceClient inventoryServiceClient) {
        this.orderRepository = orderRepository;
        this.cartServiceClient = cartServiceClient;
        this.userService = userService;
        this.sellerServiceClient = sellerServiceClient;
        this.shippingAddressService = shippingAddressService;
        this.orderEventProducer = orderEventProducer;
        this.inventoryServiceClient = inventoryServiceClient;
    }

    /**
     * Returns an order by id or throws if it does not exist
     */
    public @NonNull Order findById(@NonNull Long id) {
        return Objects.requireNonNull(orderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Cannot find order by its id: " + id)));
    }

    /**
     * Returns an order only if the current user is the buyer or an admin
     */
    public Order findByIdForCurrentUser(@NonNull Long id) {
        Order order = findById(id);
        AuthenticatedUser user = userService.getCurrentUser();

        if (user.getRoles().contains(Role.ADMIN)) {
            return order;
        }

        if (!order.getBuyerId().equals(user.getId())) {
            throw new ForbiddenException("You do not have permission to view order with id: " + id);
        }

        return order;
    }

    /**
     * Returns all orders placed by the currently logged-in buyer
     */
    public List<Order> findAllOrders() {
        AuthenticatedUser user = userService.getCurrentUser();
        if (user.getRoles().contains(Role.ADMIN)) {
            return orderRepository.findAll(Sort.by(Sort.Direction.DESC, "createdAt"));
        }
        return orderRepository.findByBuyerIdOrderByCreatedAtDesc(user.getId());
    }

    /**
     * Publishes ORDER_PLACED to Kafka so inventory and payment can process checkout
     */
    private void publishOrderPlacedEvent(Order order) {
        List<OrderLineItemEvent> items = order.getItems().stream()
                .map(item -> new OrderLineItemEvent(item.getProductId(), item.getQuantity()))
                .toList();
        OrderPlacedEvent event = new OrderPlacedEvent(
                order.getId(), order.getBuyerId(), order.getTotalAmount(), items);
        orderEventProducer.publishOrderPlaced(event);
    }

    /**
     * Publishes ORDER_CANCELLED to Kafka so inventory can release reserved stock
     */
    private void publishOrderCancelledEvents(Order order) {
        OrderCancelledEvent event = new OrderCancelledEvent(order.getId(), order.getBuyerId(),
                "Order cancelled by user");
        orderEventProducer.publishOrderCancelled(event);
    }

    /**
     * Creates an order from the buyer's cart and starts async checkout via Kafka
     */
    @Transactional
    public Order placeOrder(PlaceOrderRequest request) {
        AuthenticatedUser user = userService.getCurrentUser();
        CartDto cart = cartServiceClient.getMyCart();

        if (cart.items() == null || cart.items().isEmpty()) {
            throw new OrderProcessingException("Cannot place an order with an empty cart!");
        }

        for (CartItemDto item : cart.items()) {
            inventoryServiceClient.validateAvailableStock(item.productId(), item.quantity());
        }

        ShippingAddress shippingAddress = shippingAddressService.createAddressForCheckout(request);
        BigDecimal totalAmount = cart.total();

        Order order = new Order(user.getId(), totalAmount);
        order.setShippingAddress(shippingAddress);

        for (CartItemDto cartItem : cart.items()) {
            OrderItem orderItem = new OrderItem(
                    cartItem.productId(),
                    cartItem.productName(),
                    cartItem.sellerProfileId(),
                    cartItem.quantity(),
                    cartItem.unitPrice());
            order.addItem(orderItem);
        }

        Order savedOrder = orderRepository.save(order);
        publishOrderPlacedEvent(savedOrder);
        cartServiceClient.clearMyCart();

        return savedOrder;
    }

    /**
     * Cancels an order owned by the current user and publishes ORDER_CANCELLED
     */
    @Transactional
    public Order cancelOrder(@NonNull Long orderId) {
        Order order = findByIdForCurrentUser(orderId);

        if (!OrderStatusValidator.canCancel(order.getStatus())) {
            throw new ValidationException("Order cannot be cancelled in status: " + order.getStatus());
        }

        order.setStatus(OrderStatus.CANCELLED);
        Order savedOrder = orderRepository.save(order);
        publishOrderCancelledEvents(savedOrder);

        return savedOrder;
    }

    /**
     * Marks an order as shipped and notifies the buyer
     */
    @Transactional
    public Order markOrderShipped(@NonNull Long orderId) {
        Order order = findById(orderId);
        validateSellerOwnsOrder(order);
        OrderStatusValidator.validateCanShip(order.getStatus());

        order.setStatus(OrderStatus.SHIPPED);
        Order savedOrder = orderRepository.save(order);

        orderEventProducer.publishOrderShipped(
                new OrderShippedEvent(savedOrder.getId(), savedOrder.getBuyerId()));

        return savedOrder;
    }

    /**
     * Marks an order as delivered and notifies the buyer
     */
    @Transactional
    public Order markOrderDelivered(@NonNull Long orderId) {
        Order order = findById(orderId);
        validateSellerOwnsOrder(order);
        OrderStatusValidator.validateCanDeliver(order.getStatus());

        order.setStatus(OrderStatus.DELIVERED);
        Order savedOrder = orderRepository.save(order);

        orderEventProducer.publishOrderDelivered(
                new OrderDeliveredEvent(savedOrder.getId(), savedOrder.getBuyerId()));

        return savedOrder;
    }

    /**
     * Ensures the current seller owns at least one product in the order
     */
    private void validateSellerOwnsOrder(Order order) {
        SellerProfileDto sellerProfile = sellerServiceClient.getMySellerProfile();

        boolean ownsItem = order.getItems().stream()
                .anyMatch(item -> item.getSellerProfileId().equals(sellerProfile.id()));

        if (!ownsItem) {
            throw new ForbiddenException("Seller does not own any products in order with id: " + order.getId());
        }
    }
}
