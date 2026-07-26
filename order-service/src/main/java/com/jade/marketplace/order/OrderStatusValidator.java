package com.jade.marketplace.order;

import com.jade.marketplace.exception.ValidationException;

/**
 * A namespace class OrderStatusValidator that stores static methods to
 * validate:
 * - whether a buyer can cancel an order in the current status
 * - whether an order can move to SHIPPED
 * - whether an order can move to DELIVERED
 */
public final class OrderStatusValidator {

    /**
     * Constructor
     */
    private OrderStatusValidator() {
    }

    /**
     * Checks whether a buyer can cancel an order in the current status
     */
    public static boolean canCancel(OrderStatus status) {
        return status == OrderStatus.PENDING
                || status == OrderStatus.PROCESSING
                || status == OrderStatus.CONFIRMED;
    }

    /**
     * Validates that an order can move to SHIPPED
     */
    public static void validateCanShip(OrderStatus status) {
        if (status != OrderStatus.CONFIRMED) {
            throw new ValidationException("Only CONFIRMED orders can be marked as SHIPPED");
        }
    }

    /**
     * Validates that an order can move to DELIVERED
     */
    public static void validateCanDeliver(OrderStatus status) {
        if (status != OrderStatus.SHIPPED) {
            throw new ValidationException("Only SHIPPED orders can be marked as DELIVERED");
        }
    }
}
