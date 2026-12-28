package com.jade.inventoryservice.fulfillment;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.inventoryservice.inventory.Inventory;
import com.jade.inventoryservice.inventory.InventoryRepository;
import com.jade.inventoryservice.inventory.InventoryStockService;
import com.jade.inventoryservice.kafka.InventoryEventProducer;
import com.jade.inventoryservice.reservation.OrderInventoryState;
import com.jade.inventoryservice.reservation.OrderInventoryStateRepository;
import com.jade.inventoryservice.reservation.OrderReservation;
import com.jade.inventoryservice.reservation.OrderReservationRepository;
import com.jade.inventoryservice.reservation.ReservationStatus;
import com.jade.marketplace.shared.kafka.events.InventoryReservationFailedEvent;
import com.jade.marketplace.shared.kafka.events.InventoryReservedEvent;
import com.jade.marketplace.shared.kafka.events.OrderLineItemEvent;
import com.jade.marketplace.shared.kafka.events.OrderPlacedEvent;

import jakarta.transaction.Transactional;

/**
 * Inventory fulfillment service handles inventory steps during checkout
 *
 * Every step first locks the order's state row, so the steps of one order run one at a time whatever order or
 * concurrency their events arrive with. Product rows are always locked in ascending product id (no lock cycles).
 */
@Service
public class InventoryFulfillmentService {

    private final InventoryStockService inventoryStockService;
    private final InventoryRepository inventoryRepository;
    private final OrderReservationRepository orderReservationRepository;
    private final OrderInventoryStateRepository stateRepository;
    private final InventoryEventProducer inventoryEventProducer;

    public InventoryFulfillmentService(
            InventoryStockService inventoryStockService,
            InventoryRepository inventoryRepository,
            OrderReservationRepository orderReservationRepository,
            OrderInventoryStateRepository stateRepository,
            InventoryEventProducer inventoryEventProducer) {
        this.inventoryStockService = inventoryStockService;
        this.inventoryRepository = inventoryRepository;
        this.orderReservationRepository = orderReservationRepository;
        this.stateRepository = stateRepository;
        this.inventoryEventProducer = inventoryEventProducer;
    }

    /**
     * Reserves every line or none, and records INVENTORY_RESERVED or INVENTORY_RESERVATION_FAILED. A missing
     * inventory record or insufficient stock is a business outcome; database errors propagate and are retried.
     */
    @Transactional
    public void reserveInventoryForOrder(@NonNull OrderPlacedEvent event) {
        OrderInventoryState state = lock(event.orderId());
        if (state.isCancelled() || state.isReservationDecided()
                || orderReservationRepository.existsByOrderId(event.orderId())) {
            return;
        }
        state.decideReservation();

        String problem = null;
        Map<Long, Integer> quantities = new TreeMap<>();
        for (OrderLineItemEvent item : event.items()) {
            if (item.quantity() == null || item.quantity() <= 0) {
                problem = "Invalid quantity for product id: " + item.productId();
            } else {
                quantities.merge(item.productId(), item.quantity(), Integer::sum);
            }
        }

        Map<Long, Inventory> locked = new LinkedHashMap<>();
        for (Map.Entry<Long, Integer> line : quantities.entrySet()) {
            Inventory inventory = inventoryRepository.findByProductIdForUpdate(line.getKey()).orElse(null);
            if (inventory == null) {
                problem = "Inventory not found for product id: " + line.getKey();
            } else if (!inventory.canReserve(line.getValue())) {
                problem = "Not enough inventory for product id: " + line.getKey();
            } else {
                locked.put(line.getKey(), inventory);
            }
        }

        if (problem != null) {
            inventoryEventProducer.publishInventoryReservationFailed(
                    new InventoryReservationFailedEvent(event.orderId(), event.buyerId(), problem));
            return;
        }

        locked.forEach((productId, inventory) -> {
            inventory.makeReservation(quantities.get(productId));
            inventoryRepository.save(inventory);
            orderReservationRepository.save(
                    new OrderReservation(event.orderId(), productId, quantities.get(productId)));
        });
        inventoryEventProducer.publishInventoryReserved(
                new InventoryReservedEvent(event.orderId(), event.buyerId(), event.totalAmount()));
    }

    /**
     * Confirms reserved inventory after payment succeeds
     */
    @Transactional
    public void confirmInventoryForOrder(@NonNull Long orderId) {
        lock(orderId);
        for (OrderReservation reservation : reservations(orderId, ReservationStatus.RESERVED)) {
            inventoryStockService.confirmReservation(reservation.getProductId(), reservation.getQuantity());
            reservation.setStatus(ReservationStatus.CONFIRMED);
        }
    }

    /**
     * Releases reserved inventory when payment fails
     */
    @Transactional
    public void releaseInventoryForOrder(@NonNull Long orderId) {
        lock(orderId);
        release(orderId);
    }

    /**
     * Buyer cancellation: releases what is reserved, restocks what was already confirmed, and remembers the
     * cancellation so a reservation request that arrives later is ignored. Each reservation row changes to RELEASED
     * once, so repeating this is harmless.
     */
    @Transactional
    public void cancelInventoryForOrder(@NonNull Long orderId) {
        lock(orderId).cancel();
        for (OrderReservation reservation : reservations(orderId, ReservationStatus.CONFIRMED)) {
            inventoryStockService.restock(reservation.getProductId(), reservation.getQuantity());
            reservation.setStatus(ReservationStatus.RELEASED);
        }
        release(orderId);
    }

    private void release(Long orderId) {
        for (OrderReservation reservation : reservations(orderId, ReservationStatus.RESERVED)) {
            inventoryStockService.releaseReservation(reservation.getProductId(), reservation.getQuantity());
            reservation.setStatus(ReservationStatus.RELEASED);
        }
    }

    private OrderInventoryState lock(Long orderId) {
        stateRepository.createIfAbsent(orderId);
        return stateRepository.findForUpdate(orderId).orElseThrow();
    }

    private List<OrderReservation> reservations(Long orderId, ReservationStatus status) {
        return orderReservationRepository.findByOrderIdAndStatus(orderId, status).stream()
                .sorted(Comparator.comparing(OrderReservation::getProductId))
                .toList();
    }
}
