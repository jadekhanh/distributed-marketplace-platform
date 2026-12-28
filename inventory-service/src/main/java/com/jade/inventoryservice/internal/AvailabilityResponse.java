package com.jade.inventoryservice.internal;

import java.util.Map;

public record AvailabilityResponse(Map<Long, Integer> quantities) {
}
