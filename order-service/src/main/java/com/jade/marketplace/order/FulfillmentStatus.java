package com.jade.marketplace.order;

/** How far one seller has got with their lines of an order. Declared in order of progress. */
public enum FulfillmentStatus {
    PENDING,
    SHIPPED,
    DELIVERED;

    /**
     * The status that counts: what is recorded, but never less than what the order's own status says. The two differ
     * only for orders written by a release without fulfilment rows.
     */
    public static FulfillmentStatus of(FulfillmentStatus recorded, OrderStatus order) {
        FulfillmentStatus implied = order == OrderStatus.DELIVERED ? DELIVERED
                : order == OrderStatus.SHIPPED ? SHIPPED : PENDING;
        return recorded == null || recorded.compareTo(implied) < 0 ? implied : recorded;
    }
}
