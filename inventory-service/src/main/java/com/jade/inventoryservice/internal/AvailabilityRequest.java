package com.jade.inventoryservice.internal;

import java.util.List;

public record AvailabilityRequest(List<Long> productIds) {
}
