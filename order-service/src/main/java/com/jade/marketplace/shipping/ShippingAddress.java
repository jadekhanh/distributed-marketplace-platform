package com.jade.marketplace.shipping;

import java.time.LocalDateTime;
import java.util.Objects;

import org.hibernate.annotations.DynamicUpdate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * A row is either an entry in a buyer's address book ({@code saved}), which the buyer may change, or the address of
 * orders, which never changes.
 */
@Entity
@Table(name = "shipping_addresses")
// an edit and a change of default running together must each write only their own columns
@DynamicUpdate
public class ShippingAddress {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "recipient_name", nullable = false)
    private String recipientName;

    @Column(nullable = false, length = 500)
    private String street;

    @Column(nullable = false)
    private String city;

    @Column(nullable = false, length = 100)
    private String state;

    @Column(name = "postal_code", nullable = false, length = 20)
    private String postalCode;

    @Column(nullable = false, length = 100)
    private String country;

    @Column(nullable = false, length = 50)
    private String phone;

    // if the address is saved by the user
    @Column(nullable = false)
    private boolean saved;

    // if the address is the default address for the user
    @Column(name = "is_default", nullable = false)
    private boolean isDefault;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public ShippingAddress() {
    }

    public ShippingAddress(Long userId, String recipientName, String street, String city, String state,
            String postalCode, String country, String phone, boolean saved, boolean isDefault) {
        this.userId = userId;
        this.recipientName = recipientName;
        this.street = street;
        this.city = city;
        this.state = state;
        this.postalCode = postalCode;
        this.country = country;
        this.phone = phone;
        this.saved = saved;
        this.isDefault = isDefault;
        this.createdAt = LocalDateTime.now();
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getRecipientName() {
        return recipientName;
    }

    public String getStreet() {
        return street;
    }

    public String getCity() {
        return city;
    }

    public String getState() {
        return state;
    }

    public String getPostalCode() {
        return postalCode;
    }

    public String getCountry() {
        return country;
    }

    public String getPhone() {
        return phone;
    }

    public boolean isSaved() {
        return saved;
    }

    public boolean isDefault() {
        return isDefault;
    }

    public void setRecipientName(String recipientName) {
        this.recipientName = recipientName;
    }

    public void setStreet(String street) {
        this.street = street;
    }

    public void setCity(String city) {
        this.city = city;
    }

    public void setState(String state) {
        this.state = state;
    }

    public void setPostalCode(String postalCode) {
        this.postalCode = postalCode;
    }

    public void setCountry(String country) {
        this.country = country;
    }

    public void setPhone(String phone) {
        this.phone = phone;
    }

    public void setDefault(boolean isDefault) {
        this.isDefault = isDefault;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    /** The same address as another row: an order's (neither saved nor default) or an address book entry. */
    ShippingAddress copy(boolean saved, boolean isDefault) {
        ShippingAddress copy = new ShippingAddress(userId, recipientName, street, city, state, postalCode, country,
                phone, saved, isDefault);
        copy.createdAt = createdAt;
        return copy;
    }

    boolean sameAddressAs(ShippingAddress other) {
        return Objects.equals(recipientName, other.recipientName) && Objects.equals(street, other.street)
                && Objects.equals(city, other.city) && Objects.equals(state, other.state)
                && Objects.equals(postalCode, other.postalCode) && Objects.equals(country, other.country)
                && Objects.equals(phone, other.phone);
    }
}
