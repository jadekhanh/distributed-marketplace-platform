package com.jade.marketplace.health;

import java.time.LocalDateTime;

public record HealthResponse(String status, String service, LocalDateTime timestamp) {
}
