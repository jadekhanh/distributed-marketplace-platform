package com.jade.marketplace.order;

import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.PlatformTransactionManager;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.regex.Pattern;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.hibernate.Hibernate;

import com.jade.marketplace.client.CartDto;
import com.jade.marketplace.client.CartItemDto;
import com.jade.marketplace.client.CartServiceClient;
import com.jade.marketplace.client.InventoryServiceClient;
import com.jade.marketplace.client.NotificationServiceClient;
import com.jade.marketplace.client.SellerProfileDto;
import com.jade.marketplace.client.SellerServiceClient;
import com.jade.marketplace.exception.OrderProcessingException;
import com.jade.marketplace.exception.ResourceNotFoundException;
import com.jade.marketplace.exception.ValidationException;
import com.jade.marketplace.kafka.producer.OrderEventProducer;
import com.jade.marketplace.order.idempotency.CheckoutFingerprint;
import com.jade.marketplace.order.idempotency.CheckoutRequest;
import com.jade.marketplace.order.idempotency.CheckoutRequestRepository;
import com.jade.marketplace.shared.kafka.events.CheckoutCartLine;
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



@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final OrderRepository orderRepository;
    private final OrderFulfillmentRepository fulfillments;
    private final CartServiceClient cartServiceClient;
    private final UserService userService;
    private final SellerServiceClient sellerServiceClient;
    private final ShippingAddressService shippingAddressService;
    private final OrderEventProducer orderEventProducer;
    private final InventoryServiceClient inventoryServiceClient;

    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,128}");

    private final CheckoutRequestRepository checkoutRequests;

    private final TransactionTemplate transactions;
    private final TransactionTemplate reads;
    private final TransactionTemplate checkoutTransactions;
    private final KeyedLocks checkoutLocks = new KeyedLocks();

    public OrderService(
            CheckoutRequestRepository checkoutRequests,
            OrderRepository orderRepository,
            OrderFulfillmentRepository fulfillments,
            CartServiceClient cartServiceClient,
            UserService userService,
            SellerServiceClient sellerServiceClient,
            ShippingAddressService shippingAddressService,
            NotificationServiceClient notificationServiceClient,
            OrderEventProducer orderEventProducer,
            InventoryServiceClient inventoryServiceClient,
            PlatformTransactionManager transactionManager) {
        this.checkoutRequests = checkoutRequests;
        this.orderRepository = orderRepository;
        this.fulfillments = fulfillments;
        this.cartServiceClient = cartServiceClient;
        this.userService = userService;
        this.sellerServiceClient = sellerServiceClient;
        this.shippingAddressService = shippingAddressService;
        this.orderEventProducer = orderEventProducer;
        this.inventoryServiceClient = inventoryServiceClient;
        this.transactions = new TransactionTemplate(transactionManager);
        // READ_COMMITTED: what is read after the order lock must include what its previous holder committed
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        // one snapshot, so status, progress and address agree with each other
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.reads.setReadOnly(true);
        // READ_COMMITTED: the waiter of a concurrent request must see the order the first one committed
        this.checkoutTransactions = new TransactionTemplate(transactionManager);
        this.checkoutTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * Returns an order by id or throws if it does not exist
     */
    public @NonNull Order findById(@NonNull Long id) {
        return Objects.requireNonNull(orderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Cannot find order by its id: " + id)));
    }

    /**
     * Returns an order, with its items and address, only if the current user is the buyer or an admin. To anyone else
     * it does not exist.
     */
    public Order findByIdForCurrentUser(@NonNull Long id) {
        Order order = orderRepository.findWithDetailsById(id).orElseThrow(() -> notFound(id));
        requireBuyerOrAdmin(order);
        return order;
    }

    private void requireBuyerOrAdmin(Order order) {
        AuthenticatedUser user = userService.getCurrentUser();
        if (!user.getRoles().contains(Role.ADMIN) && !order.getBuyerId().equals(user.getId())) {
            // ids only; the caller is told the same as for an order that does not exist
            log.info("Order {} refused to user {}: not its buyer", order.getId(), user.getId());
            throw notFound(order.getId());
        }
    }

    /** One answer for a missing order and for someone else's, so order ids cannot be probed. */
    private static ResourceNotFoundException notFound(Long orderId) {
        return new ResourceNotFoundException("Cannot find order by its id: " + orderId);
    }

    private Order lockOrder(@NonNull Long id) {
        return orderRepository.findByIdForUpdate(id).orElseThrow(() -> notFound(id));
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

    /** The order with what the API exposes loaded, for returning it outside the transaction. */
    private static Order loaded(Order order) {
        Hibernate.initialize(order.getItems());
        Hibernate.initialize(order.getShippingAddress());
        return order;
    }

    /**
     * Publishes ORDER_PLACED to Kafka so inventory and payment can process checkout
     */
    private void publishOrderPlacedEvent(Order order, List<CartItemDto> checkedOut) {
        List<OrderLineItemEvent> items = order.getItems().stream()
                .map(item -> new OrderLineItemEvent(item.getProductId(), item.getQuantity()))
                .toList();
        OrderPlacedEvent event = new OrderPlacedEvent(
                order.getId(), order.getBuyerId(), order.getTotalAmount(), items,
                checkedOut.stream()
                        .filter(item -> item.cartItemId() != null && item.revision() != null)
                        .map(item -> new CheckoutCartLine(item.cartItemId(), item.productId(), item.revision(),
                                item.quantity()))
                        .toList());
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
     * Creates an order from the buyer's cart and starts async checkout via Kafka.
     *
     * <p>One order per (buyer, idempotency key). The cart and stock reads happen first, with no transaction or
     * database connection held; only then is one short transaction opened that claims the key, writes the order and
     * its outbox row. A failed checkout therefore leaves the key free, and a repeat of a committed one returns that
     * order without reading the cart again.
     *
     * <p>Repeats that arrive while the first is still running wait for it in this process. Across processes the
     * claim on the key still allows only one order.
     */
    public Order placeOrder(PlaceOrderRequest request, String idempotencyKey) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new ValidationException("idempotencyKey must be 8-128 characters from A-Z a-z 0-9 . _ : -");
        }
        AuthenticatedUser user = userService.getCurrentUser();
        String fingerprint = CheckoutFingerprint.of(request);
        return checkoutLocks.withLock(user.getId() + "/" + idempotencyKey,
                () -> checkout(user.getId(), idempotencyKey, fingerprint, request));
    }

    private Order checkout(Long buyerId, String key, String fingerprint, PlaceOrderRequest request) {
        Optional<Order> committed = committedOrder(buyerId, key, fingerprint);
        if (committed.isPresent()) {
            return committed.get();
        }
        CartDto cart;
        try {
            cart = readValidatedCart();
        } catch (RuntimeException failure) {
            // another process may have committed this key meanwhile, which empties the cart and takes the stock
            return committedOrder(buyerId, key, fingerprint).orElseThrow(() -> failure);
        }
        return checkoutTransactions.execute(status -> createOrder(buyerId, key, fingerprint, request, cart));
    }

    private Optional<Order> committedOrder(Long buyerId, String key, String fingerprint) {
        return checkoutTransactions.execute(status -> checkoutRequests
                .findById(new CheckoutRequest.Key(buyerId, key))
                .map(attempt -> {
                    requireSameRequest(attempt, fingerprint);
                    return attempt.getOrderId() == null ? null : loaded(findById(attempt.getOrderId()));
                }));
    }

    private static void requireSameRequest(CheckoutRequest attempt, String fingerprint) {
        if (!attempt.getRequestFingerprint().equals(fingerprint)) {
            throw new ValidationException("idempotencyKey was already used for a different checkout request");
        }
    }

    /** Remote reads only. The stock check is advisory: inventory-service reserves atomically later. */
    private CartDto readValidatedCart() {
        CartDto cart = cartServiceClient.getMyCart();

        if (cart.items() == null || cart.items().isEmpty()) {
            throw new OrderProcessingException("Cannot place an order with an empty cart!");
        }

        for (CartItemDto item : cart.items()) {
            inventoryServiceClient.validateAvailableStock(item.productId(), item.quantity());
        }
        return cart;
    }

    private Order createOrder(Long buyerId, String key, String fingerprint, PlaceOrderRequest request, CartDto cart) {
        checkoutRequests.claim(buyerId, key, fingerprint, LocalDateTime.now());
        CheckoutRequest attempt = checkoutRequests.findForUpdate(buyerId, key).orElseThrow();
        requireSameRequest(attempt, fingerprint);
        if (attempt.getOrderId() != null) {
            return loaded(findById(attempt.getOrderId()));
        }

        ShippingAddress shippingAddress = shippingAddressService.createAddressForCheckout(request);
        BigDecimal totalAmount = cart.total();

        Order order = new Order(buyerId, totalAmount);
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
        fulfillments.saveAll(sellersOf(savedOrder).stream()
                .map(seller -> new OrderFulfillment(savedOrder.getId(), seller, FulfillmentStatus.PENDING))
                .toList());
        // outbox insert, same transaction. cart-service removes the ordered quantities when it receives the event,
        // so a failed checkout never touches the cart and anything added since this snapshot stays in it.
        publishOrderPlacedEvent(savedOrder, cart.items());
        attempt.complete(savedOrder.getId());

        return savedOrder;
    }

    /**
     * Cancels an order owned by the current user and publishes ORDER_CANCELLED
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Order cancelOrder(@NonNull Long orderId) {
        Order order = lockOrder(orderId);
        requireBuyerOrAdmin(order);

        if (!OrderStatusValidator.canCancel(order.getStatus())) {
            throw new ValidationException("Order cannot be cancelled in status: " + order.getStatus());
        }
        // a multi-seller order stays CONFIRMED until the last seller ships, but what has left cannot be cancelled
        if (fulfillments.existsByOrderIdAndStatusNot(orderId, FulfillmentStatus.PENDING)) {
            throw new ValidationException("Order cannot be cancelled after a seller has shipped");
        }

        order.setStatus(OrderStatus.CANCELLED);
        Order savedOrder = orderRepository.save(order);
        publishOrderCancelledEvents(savedOrder);

        return loaded(savedOrder);
    }

    /**
     * Marks the current seller's lines as shipped. The order becomes SHIPPED, and the buyer is told, once every
     * seller in it has shipped.
     */
    public SellerFulfillment markOrderShipped(@NonNull Long orderId) {
        return fulfil(orderId, FulfillmentStatus.SHIPPED);
    }

    /**
     * Marks the current seller's lines as delivered. The order becomes DELIVERED, and the buyer is told, once every
     * seller in it has delivered.
     */
    public SellerFulfillment markOrderDelivered(@NonNull Long orderId) {
        return fulfil(orderId, FulfillmentStatus.DELIVERED);
    }

    /**
     * Every fulfilment change and every cancellation takes the order row lock first and nothing else, so sellers of
     * one order and a cancelling buyer are applied one after another.
     */
    private SellerFulfillment fulfil(Long orderId, FulfillmentStatus target) {
        // remote call before the transaction, so no connection or lock waits for seller-service
        SellerProfileDto seller = sellerServiceClient.getMySellerProfile();
        return transactions.execute(tx -> {
            Order order = lockOrder(orderId);
            validateSellerOwnsOrder(order, seller);
            if (target == FulfillmentStatus.SHIPPED) {
                OrderStatusValidator.validateCanShip(order.getStatus());
            } else if (order.getStatus() != OrderStatus.CONFIRMED && order.getStatus() != OrderStatus.SHIPPED) {
                OrderStatusValidator.validateCanDeliver(order.getStatus());
            }

            Map<Long, OrderFulfillment> bySeller = fulfillmentsOf(order);
            OrderFulfillment own = bySeller.get(seller.id());
            if (target == FulfillmentStatus.SHIPPED) {
                if (own.getStatus() != FulfillmentStatus.PENDING) {
                    throw new ValidationException("Your items in this order have already been shipped");
                }
                own.ship();
            } else {
                if (own.getStatus() == FulfillmentStatus.DELIVERED) {
                    throw new ValidationException("Your items in this order have already been delivered");
                }
                if (own.getStatus() == FulfillmentStatus.PENDING) {
                    throw new ValidationException("Only SHIPPED orders can be marked as DELIVERED");
                }
                own.deliver();
            }
            fulfillments.saveAll(bySeller.values());
            advance(order, bySeller.values());
            Order savedOrder = orderRepository.save(order);

            return SellerFulfillment.of(savedOrder, seller.id(), own.getStatus());
        });
    }

    /**
     * The current seller's own part of an order, without changing anything. Closed sellers keep this for the orders
     * they still have to fulfil.
     */
    public SellerFulfillment sellerFulfillment(@NonNull Long orderId) {
        SellerProfileDto seller = sellerServiceClient.getMySellerProfile();
        return reads.execute(tx -> {
            Order order = orderRepository.findWithDetailsById(orderId).orElseThrow(() -> notFound(orderId));
            validateSellerOwnsOrder(order, seller);
            FulfillmentStatus recorded = fulfillments.findByOrderId(orderId).stream()
                    .filter(row -> row.getSellerProfileId().equals(seller.id()))
                    .map(OrderFulfillment::getStatus)
                    .findFirst()
                    .orElse(null);
            return SellerFulfillment.of(order, seller.id(), FulfillmentStatus.of(recorded, order.getStatus()));
        });
    }

    /** One row per seller in the order, creating any that an older release did not write. */
    private Map<Long, OrderFulfillment> fulfillmentsOf(Order order) {
        Map<Long, OrderFulfillment> bySeller = new LinkedHashMap<>();
        fulfillments.findByOrderId(order.getId()).forEach(row -> bySeller.put(row.getSellerProfileId(), row));
        for (Long sellerId : sellersOf(order)) {
            bySeller.computeIfAbsent(sellerId,
                    id -> new OrderFulfillment(order.getId(), id, FulfillmentStatus.PENDING))
                    .reconcile(order.getStatus());
        }
        return bySeller;
    }

    private static List<Long> sellersOf(Order order) {
        return order.getItems().stream().map(OrderItem::getSellerProfileId).distinct().toList();
    }

    /** Moves the order as far as all its sellers have got, publishing each step once. */
    private void advance(Order order, Collection<OrderFulfillment> parts) {
        if (order.getStatus() == OrderStatus.CONFIRMED
                && parts.stream().allMatch(part -> part.getStatus() != FulfillmentStatus.PENDING)) {
            order.setStatus(OrderStatus.SHIPPED);
            orderEventProducer.publishOrderShipped(new OrderShippedEvent(order.getId(), order.getBuyerId()));
        }
        if (order.getStatus() == OrderStatus.SHIPPED
                && parts.stream().allMatch(part -> part.getStatus() == FulfillmentStatus.DELIVERED)) {
            order.setStatus(OrderStatus.DELIVERED);
            orderEventProducer.publishOrderDelivered(new OrderDeliveredEvent(order.getId(), order.getBuyerId()));
        }
    }

    /**
     * Ensures the current seller owns at least one product in the order
     */
    private void validateSellerOwnsOrder(Order order, SellerProfileDto sellerProfile) {
        boolean ownsItem = order.getItems().stream()
                .anyMatch(item -> item.getSellerProfileId().equals(sellerProfile.id()));

        if (!ownsItem) {
            log.info("Order {} refused to seller profile {}: none of its items are theirs", order.getId(),
                    sellerProfile.id());
            throw notFound(order.getId());
        }
    }
}
