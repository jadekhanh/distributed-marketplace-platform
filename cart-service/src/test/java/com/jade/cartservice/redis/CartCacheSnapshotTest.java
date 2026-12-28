package com.jade.cartservice.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jade.cartservice.cart.Cart;
import com.jade.cartservice.cart.CartItem;

/** Pure serialization behaviour of the cart cache snapshot; synthetic data only. */
class CartCacheSnapshotTest {

    private final CartCacheSerializer serializer = new CartCacheSerializer(new ObjectMapper());

    private static Cart sample() {
        Cart cart = Cart.restored(8L, 42L, LocalDateTime.of(2026, 1, 2, 3, 4, 5, 678_000_000));
        cart.restoreItem(CartItem.restored(100L, 9L, 3));
        cart.restoreItem(CartItem.restored(101L, 10L, 1));
        return cart;
    }

    @Test
    void roundTripKeepsIdsQuantitiesOwnerAndPersistedTimestamp() {
        Cart original = sample();
        Cart copy = serializer.deserialize(serializer.serialize(original), 42L).orElseThrow();

        assertThat(copy.getId()).isEqualTo(8L);
        assertThat(copy.getUserId()).isEqualTo(42L);
        assertThat(copy.getUpdatedAt()).isEqualTo(original.getUpdatedAt());
        assertThat(copy.getItems()).extracting(CartItem::getId).containsExactly(100L, 101L);
        assertThat(copy.getItems()).extracting(CartItem::getProductId).containsExactly(9L, 10L);
        assertThat(copy.getItems()).extracting(CartItem::getQuantity).containsExactly(3, 1);
        assertThat(copy.getItems()).allSatisfy(i -> assertThat(i.getCart()).isSameAs(copy));
    }

    @Test
    void restoringDoesNotBumpTheTimestampToNow() {
        Cart copy = serializer.deserialize(serializer.serialize(sample()), 42L).orElseThrow();
        assertThat(copy.getUpdatedAt().getYear()).isEqualTo(2026);
        assertThat(copy.getUpdatedAt()).isEqualTo(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 678_000_000));
    }

    @Test
    void legacyEntriesWithoutVersionItemIdsOrTimestampAreRejected() {
        String legacy = "{\"id\":8,\"userId\":42,\"items\":[{\"productId\":9,\"quantity\":3}]}";
        assertThat(serializer.deserialize(legacy, 42L)).isEmpty();
    }

    @Test
    void incompleteOrCorruptEntriesAreRejected() {
        assertThat(serializer.deserialize("not json", 42L)).isEmpty();
        assertThat(serializer.deserialize("", 42L)).isEmpty();
        assertThat(serializer.deserialize("{\"version\":2,\"id\":8,\"userId\":42,\"updatedAt\":\"bogus\",\"items\":[]}", 42L)).isEmpty();
        assertThat(serializer.deserialize("{\"version\":99,\"id\":8,\"userId\":42,\"updatedAt\":\"2026-01-02T03:04:05\",\"items\":[]}", 42L)).isEmpty();
        assertThat(serializer.deserialize("{\"version\":2,\"id\":8,\"userId\":42,\"updatedAt\":\"2026-01-02T03:04:05\",\"items\":[{\"id\":null,\"productId\":9,\"quantity\":1}]}", 42L)).isEmpty();
    }

    @Test
    void anotherUsersEntryIsRejected() {
        assertThat(serializer.deserialize(serializer.serialize(sample()), 43L)).isEmpty();
    }

    @Test
    void emptyCartRoundTrips() {
        Cart empty = Cart.restored(5L, 42L, LocalDateTime.of(2026, 5, 6, 7, 8));
        Cart copy = serializer.deserialize(serializer.serialize(empty), 42L).orElseThrow();
        assertThat(copy.getItems()).isEmpty();
        assertThat(copy.getUpdatedAt()).isEqualTo(empty.getUpdatedAt());
    }
}
