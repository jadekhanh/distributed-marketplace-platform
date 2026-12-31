package com.jade.marketplace.shipping;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body for placing an order with a shipping address
 */
public record PlaceOrderRequest(

                @NotBlank(message = "Recipient name is required") @Size(max = 255, message = "Recipient name can only have at most 255 characters")
                String recipientName,

                @NotBlank(message = "Street is required") @Size(max = 500, message = "Street can only have at most 500 characters")
                String street,

                @NotBlank(message = "City is required") @Size(max = 255, message = "City can only have at most 255 characters")
                String city,

                @NotBlank(message = "State is required") @Size(max = 100, message = "State can only have at most 100 characters")
                String state,

                @NotBlank(message = "Postal code is required") @Size(max = 20, message = "Postal code can only have at most 20 characters")
                String postalCode,

                @NotBlank(message = "Country is required") @Size(max = 100, message = "Country can only have at most 100 characters")
                String country,

                @NotBlank(message = "Phone number is required") @Size(max = 50, message = "Phone can only have at most 50 characters")
                String phone,

                boolean saveAddress

) {
}
