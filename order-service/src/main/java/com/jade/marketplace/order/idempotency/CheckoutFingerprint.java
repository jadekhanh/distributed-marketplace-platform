package com.jade.marketplace.order.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.marketplace.shipping.PlaceOrderRequest;

/**
 * Identifies what the client asked for: the arguments of placeOrder and nothing else. The cart is deliberately not
 * part of it, because it is normally already cleared when a client retries after losing the response.
 */
public final class CheckoutFingerprint {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CheckoutFingerprint() {
    }

    public static String of(PlaceOrderRequest r) {
        try {
            // a JSON array keeps field boundaries, so ("ab","c") and ("a","bc") differ
            byte[] canonical = MAPPER.writeValueAsString(List.of("v1", r.recipientName(), r.street(), r.city(),
                    r.state(), r.postalCode(), r.country(), r.phone(), r.saveAddress()))
                    .getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
