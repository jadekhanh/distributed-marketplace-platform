package com.jade.marketplace.shipping;

import jakarta.validation.constraints.Size;

/**
 * Data required for updating a saved shipping address
 * All fields are optional so the buyer can update only what is requested
 */
public record UpdateShippingAddressRequest(

                @Size(max = 255, message = "Recipient name can only have at most 255 characters") String recipientName,

                @Size(max = 500, message = "Street can only have at most 500 characters") String street,

                @Size(max = 255, message = "City can only have at most 255 characters") String city,

                @Size(max = 100, message = "State can only have at most 100 characters") String state,

                @Size(max = 20, message = "Postal code can only have at most 20 characters") String postalCode,

                @Size(max = 100, message = "Country can only have at most 100 characters") String country,

                @Size(max = 50, message = "Phone can only have at most 50 characters") String phone

) {
}
