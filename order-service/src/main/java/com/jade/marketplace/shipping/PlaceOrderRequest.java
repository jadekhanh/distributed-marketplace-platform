package com.jade.marketplace.shipping;

import jakarta.validation.constraints.NotBlank;

/**
 * Request body for placing an order with a shipping address
 */
public record PlaceOrderRequest(

                @NotBlank(message = "Recipient name is required") String recipientName,

                @NotBlank(message = "Street is required") String street,

                @NotBlank(message = "City is required") String city,

                @NotBlank(message = "State is required") String state,

                @NotBlank(message = "Postal code is required") String postalCode,

                @NotBlank(message = "Country is required") String country,

                @NotBlank(message = "Phone number is required") String phone,

                boolean saveAddress

) {
}
