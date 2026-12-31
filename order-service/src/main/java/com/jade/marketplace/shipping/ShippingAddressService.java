package com.jade.marketplace.shipping;

import java.util.List;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import com.jade.marketplace.exception.ResourceNotFoundException;
import com.jade.marketplace.order.OrderRepository;
import com.jade.marketplace.security.AuthenticatedUser;
import com.jade.marketplace.user.UserService;

import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ShippingAddressService {

    private final ShippingAddressRepository shippingAddressRepository;
    private final OrderRepository orderRepository;
    private final UserService userService;

    public ShippingAddressService(
            ShippingAddressRepository shippingAddressRepository,
            OrderRepository orderRepository,
            UserService userService) {
        this.shippingAddressRepository = shippingAddressRepository;
        this.orderRepository = orderRepository;
        this.userService = userService;
    }

    /**
     * Creates the address of a new order, a row of its own that nothing edits afterwards. With saveAddress the
     * address also goes into the buyer's address book, unless an identical entry is already there.
     */
    @Transactional
    public ShippingAddress createAddressForCheckout(PlaceOrderRequest request) {
        AuthenticatedUser user = userService.getCurrentUser();

        ShippingAddress forOrder = new ShippingAddress(
                user.getId(),
                request.recipientName(),
                request.street(),
                request.city(),
                request.state(),
                request.postalCode(),
                request.country(),
                request.phone(),
                false,
                false);

        if (request.saveAddress()) {
            addToAddressBook(forOrder);
        }
        return shippingAddressRepository.save(forOrder);
    }

    private void addToAddressBook(ShippingAddress address) {
        List<ShippingAddress> saved = shippingAddressRepository
                .findByUserIdAndSavedTrueOrderByCreatedAtDesc(address.getUserId());
        if (saved.stream().noneMatch(address::sameAddressAs)) {
            boolean first = saved.stream().noneMatch(ShippingAddress::isDefault);
            shippingAddressRepository.save(address.copy(true, first));
        }
    }

    /**
     * Orders placed before checkout copied the address point at the address book's own row. Move them to a copy before
     * that row is changed or deleted. The caller holds the row lock.
     */
    private void keepForOrders(ShippingAddress address) {
        if (orderRepository.existsByShippingAddress_Id(address.getId())) {
            ShippingAddress copy = shippingAddressRepository.save(address.copy(false, false));
            orderRepository.moveOrdersToAddress(address, copy);
        }
    }

    /**
     * Returns the current user's saved shipping addresses, newest first
     */
    public List<ShippingAddress> findSavedAddresses() {
        AuthenticatedUser user = userService.getCurrentUser();
        return shippingAddressRepository.findByUserIdAndSavedTrueOrderByCreatedAtDesc(user.getId());
    }

    /**
     * Updates a saved shipping address owned by the current user
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ShippingAddress updateShippingAddress(@NonNull Long id, UpdateShippingAddressRequest request) {
        ShippingAddress shippingAddress = lockOwnedSavedAddress(id);
        keepForOrders(shippingAddress);

        if (request.recipientName() != null && !request.recipientName().isBlank()) {
            shippingAddress.setRecipientName(request.recipientName());
        }
        if (request.street() != null && !request.street().isBlank()) {
            shippingAddress.setStreet(request.street());
        }
        if (request.city() != null && !request.city().isBlank()) {
            shippingAddress.setCity(request.city());
        }
        if (request.state() != null && !request.state().isBlank()) {
            shippingAddress.setState(request.state());
        }
        if (request.postalCode() != null && !request.postalCode().isBlank()) {
            shippingAddress.setPostalCode(request.postalCode());
        }
        if (request.country() != null && !request.country().isBlank()) {
            shippingAddress.setCountry(request.country());
        }
        if (request.phone() != null && !request.phone().isBlank()) {
            shippingAddress.setPhone(request.phone());
        }

        return shippingAddressRepository.save(shippingAddress);
    }

    /**
     * Deletes a saved address. Orders placed with it keep their copy.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean deleteShippingAddress(@NonNull Long id) {
        ShippingAddress shippingAddress = lockOwnedSavedAddress(id);
        keepForOrders(shippingAddress);

        boolean wasDefault = shippingAddress.isDefault();
        Long userId = shippingAddress.getUserId();

        shippingAddressRepository.delete(shippingAddress);

        if (wasDefault) {
            List<ShippingAddress> remainingSavedAddresses = shippingAddressRepository
                    .findByUserIdAndSavedTrueOrderByCreatedAtDesc(userId);
            if (!remainingSavedAddresses.isEmpty()) {
                ShippingAddress newDefault = remainingSavedAddresses.get(0);
                newDefault.setDefault(true);
                shippingAddressRepository.save(newDefault);
            }
        }

        return true;
    }

    /**
     * Sets one saved address as the current user's default shipping address
     */
    @Transactional
    public ShippingAddress setDefaultShippingAddress(@NonNull Long id) {
        ShippingAddress shippingAddress = findOwnedSavedAddress(id);
        Long userId = shippingAddress.getUserId();

        shippingAddressRepository.findByUserIdAndSavedTrueOrderByCreatedAtDesc(userId).forEach(address -> {
            if (address.isDefault()) {
                address.setDefault(false);
                shippingAddressRepository.save(address);
            }
        });

        shippingAddress.setDefault(true);
        return shippingAddressRepository.save(shippingAddress);
    }

    /**
     * Loads a saved address only if it belongs to the current user
     */
    private ShippingAddress findOwnedSavedAddress(Long id) {
        AuthenticatedUser user = userService.getCurrentUser();
        return shippingAddressRepository.findByIdAndUserIdAndSavedTrue(id, user.getId())
                .orElseThrow(() -> notFound(id));
    }

    private ShippingAddress lockOwnedSavedAddress(Long id) {
        AuthenticatedUser user = userService.getCurrentUser();
        return shippingAddressRepository.findSavedForUpdate(id, user.getId()).orElseThrow(() -> notFound(id));
    }

    private static ResourceNotFoundException notFound(Long id) {
        return new ResourceNotFoundException("Saved shipping address cannot be found: " + id);
    }
}
