package com.jade.inventoryservice.reservation;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface OrderReservationRepository extends JpaRepository<OrderReservation, Long> {

    List<OrderReservation> findByOrderIdAndStatus(Long orderId, ReservationStatus status);

    boolean existsByOrderId(Long orderId);
}
