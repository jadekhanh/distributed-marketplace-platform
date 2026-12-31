package com.jade.marketplace.order;

import java.math.BigDecimal;
import java.util.List;

import com.jade.marketplace.shipping.ShippingAddress;

/**
 * What a seller is told about an order: their own part of it and where to send it. It is built from plain values and
 * holds no reference to the order, so nothing about the buyer's account or other sellers can be reached through it.
 * Add a field only if a seller needs it to fulfil.
 */
public record SellerFulfillment(
        Long id,
        OrderStatus status,
        String fulfillmentStatus,
        List<Item> items,
        BigDecimal subtotal,
        Address shippingAddress) {

    public record Item(Integer quantity, BigDecimal unitPrice, Product product) {
    }

    public record Product(Long id, String name, BigDecimal price) {
    }

    public record Address(String recipientName, String street, String city, String state, String postalCode,
            String country, String phone) {
    }

    /** Call inside the transaction: reads the order's lines and address. */
    static SellerFulfillment of(Order order, Long sellerProfileId, FulfillmentStatus progress) {
        List<Item> own = order.getItems().stream()
                .filter(item -> item.getSellerProfileId().equals(sellerProfileId))
                .map(item -> new Item(item.getQuantity(), item.getUnitPrice(),
                        new Product(item.getProductId(), item.getProductName(), item.getUnitPrice())))
                .toList();
        BigDecimal subtotal = own.stream()
                .map(item -> item.unitPrice().multiply(BigDecimal.valueOf(item.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        // the address is for delivering: not before the order is confirmed, not once delivered or cancelled
        boolean toDeliver = (order.getStatus() == OrderStatus.CONFIRMED || order.getStatus() == OrderStatus.SHIPPED)
                && progress != FulfillmentStatus.DELIVERED;
        ShippingAddress to = toDeliver ? order.getShippingAddress() : null;
        return new SellerFulfillment(order.getId(), order.getStatus(), progress.name(), own, subtotal,
                to == null ? null : new Address(to.getRecipientName(), to.getStreet(), to.getCity(), to.getState(),
                        to.getPostalCode(), to.getCountry(), to.getPhone()));
    }
}
