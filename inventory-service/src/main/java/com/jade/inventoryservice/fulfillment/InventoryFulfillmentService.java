package com.jade.inventoryservice.fulfillment;

import java.util.ArrayList;
import java.util.List;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.inventoryservice.exception.ProductOutOfStockException;
import com.jade.inventoryservice.inventory.InventoryStockService;
import com.jade.inventoryservice.kafka.InventoryEventProducer;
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
 * Responsibilities:
 * - Reserve inventory when an order is placed
 * - Confirm inventory after payment succeeds
 * - Release inventory when checkout is cancelled or payment fails
 */
@Service
public class InventoryFulfillmentService {

    private final InventoryStockService inventoryStockService;
    private final OrderReservationRepository orderReservationRepository;
    private final InventoryEventProducer inventoryEventProducer;

    // constructor
    public InventoryFulfillmentService(
            InventoryStockService inventoryStockService,
            OrderReservationRepository orderReservationRepository,
            InventoryEventProducer inventoryEventProducer) {
        this.inventoryStockService = inventoryStockService;
        this.orderReservationRepository = orderReservationRepository;
        this.inventoryEventProducer = inventoryEventProducer;
    }

    /**
     * Reserves inventory for each order item and publishes INVENTORY_RESERVED or INVENTORY_RESERVATION_FAILED
     */
    @Transactional
    public void reserveInventoryForOrder(@NonNull OrderPlacedEvent event) {
        if (orderReservationRepository.existsByOrderId(event.orderId())) {
            return;
        }

        List<OrderReservation> reserved = new ArrayList<>();

        try {
            for (OrderLineItemEvent item : event.items()) {
                inventoryStockService.reserveStock(item.productId(), item.quantity());
                reserved.add(orderReservationRepository.save(
                        new OrderReservation(event.orderId(), item.productId(), item.quantity())));
            }

            inventoryEventProducer.publishInventoryReserved(
                    new InventoryReservedEvent(event.orderId(), event.buyerId(), event.totalAmount()));
        } catch (ProductOutOfStockException e) {
            releaseReservations(reserved);
            inventoryEventProducer.publishInventoryReservationFailed(
                    new InventoryReservationFailedEvent(event.orderId(), event.buyerId(), e.getMessage()));
        }
    }

    /**
     * Confirms reserved inventory after payment succeeds
     */
    @Transactional
    public void confirmInventoryForOrder(@NonNull Long orderId) {
        for (OrderReservation reservation : findActiveReservations(orderId)) {
            inventoryStockService.confirmReservation(reservation.getProductId(), reservation.getQuantity());
            reservation.setStatus(ReservationStatus.CONFIRMED);
            orderReservationRepository.save(reservation);
        }
    }

    /**
     * Releases reserved inventory when checkout is cancelled or payment fails
     */
    @Transactional
    public void releaseInventoryForOrder(@NonNull Long orderId) {
        for (OrderReservation reservation : findActiveReservations(orderId)) {
            inventoryStockService.releaseReservation(reservation.getProductId(), reservation.getQuantity());
            reservation.setStatus(ReservationStatus.RELEASED);
            orderReservationRepository.save(reservation);
        }
    }

    /**
     * Finds active reservations for an order
     */
    private List<OrderReservation> findActiveReservations(Long orderId) {
        return orderReservationRepository.findByOrderIdAndStatus(orderId, ReservationStatus.RESERVED);
    }

    /**
     * Rolls back partial reservations when checkout fails mid-way
     */
    private void releaseReservations(List<OrderReservation> reservations) {
        for (OrderReservation reservation : reservations) {
            inventoryStockService.releaseReservation(reservation.getProductId(), reservation.getQuantity());
            reservation.setStatus(ReservationStatus.RELEASED);
            orderReservationRepository.save(reservation);
        }
    }
}
