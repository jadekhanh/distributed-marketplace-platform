package com.jade.sellerservice.seller;

import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.graphql.GraphQlTest;
import org.springframework.context.annotation.Import;
import org.springframework.graphql.test.tester.GraphQlTester;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.jade.sellerservice.client.CatalogServiceClient;
import com.jade.sellerservice.client.CatalogServiceClient.ProductSummaryDto;
import com.jade.sellerservice.client.OrderServiceClient;
import com.jade.sellerservice.client.OrderServiceClient.SellerOrderDto;
import com.jade.sellerservice.client.OrderServiceClient.SellerOrderItemDto;

/**
 * Loads the service's real schema resources and real resolvers. Remote services are test doubles;
 * the dashboard maths runs through the real SellerDashboardService. Synthetic data only.
 */
@GraphQlTest(SellerQuery.class)
@Import(SellerDashboardService.class)
class SellerGraphQlContractTest {

    @Autowired GraphQlTester graphQl;
    @MockitoBean SellerService sellerService;
    @MockitoBean OrderServiceClient orderClient;
    @MockitoBean CatalogServiceClient catalogClient;

    private static SellerProfile profile(long id, long userId) {
        SellerProfile p = new SellerProfile(userId, "Synthetic Store " + id, "synthetic description");
        p.setId(id);
        return p;
    }

    @Test
    void sellerProfileExposesOwningUserIdInsteadOfAnUndefinedUserType() {
        when(sellerService.findById(3L)).thenReturn(profile(3, 77));
        graphQl.document("{ seller(id: 3) { id userId storeName description active createdAt } }")
                .execute().errors().verify()
                .path("seller.id").entity(String.class).isEqualTo("3")
                .path("seller.userId").entity(String.class).isEqualTo("77")
                .path("seller.storeName").entity(String.class).isEqualTo("Synthetic Store 3")
                .path("seller.active").entity(Boolean.class).isEqualTo(true);
    }

    @Test
    void sellersListResolves() {
        when(sellerService.findAllSellers()).thenReturn(List.of(profile(1, 10), profile(2, 20)));
        graphQl.document("{ sellers { id userId } }").execute().errors().verify()
                .path("sellers[1].userId").entity(String.class).isEqualTo("20");
    }

    @Test
    void dashboardMapsOrderAndProductDtosAndComputesRevenueForThisSellerOnly() {
        when(sellerService.getSellerProfile()).thenReturn(profile(3, 77));
        var mine = new SellerOrderItemDto(10L, "Plush", 3L, 2, new BigDecimal("5.50"));
        var other = new SellerOrderItemDto(11L, "Other", 99L, 1, new BigDecimal("100.00"));
        var confirmed = new SellerOrderDto(1L, "CONFIRMED", "PENDING", LocalDateTime.of(2030, 1, 2, 3, 4, 5), List.of(mine, other));
        var pending = new SellerOrderDto(2L, "PENDING", "PENDING", null, List.of(mine));
        when(orderClient.getOrdersBySeller(3L)).thenReturn(List.of(confirmed, pending));
        when(catalogClient.getProductsBySeller(3L)).thenReturn(List.of(new ProductSummaryDto(10L, "Plush", new BigDecimal("5.50"), 4)));

        graphQl.document("""
                { sellerDashboard {
                    totalRevenue totalOrders pendingFulfillmentCount
                    orders { id status fulfillmentStatus createdAt items { productId productName sellerProfileId quantity unitPrice } }
                    products { id name price quantity }
                } }""")
                .execute().errors().verify()
                .path("sellerDashboard.totalRevenue").entity(Double.class).isEqualTo(11.0)
                .path("sellerDashboard.totalOrders").entity(Integer.class).isEqualTo(2)
                .path("sellerDashboard.pendingFulfillmentCount").entity(Integer.class).isEqualTo(1)
                .path("sellerDashboard.orders[0].id").entity(String.class).isEqualTo("1")
                .path("sellerDashboard.orders[0].status").entity(String.class).isEqualTo("CONFIRMED")
                .path("sellerDashboard.orders[0].fulfillmentStatus").entity(String.class).isEqualTo("PENDING")
                .path("sellerDashboard.orders[0].createdAt").entity(String.class).isEqualTo("2030-01-02T03:04:05")
                .path("sellerDashboard.orders[0].items[0].productName").entity(String.class).isEqualTo("Plush")
                .path("sellerDashboard.orders[0].items[0].sellerProfileId").entity(String.class).isEqualTo("3")
                .path("sellerDashboard.orders[0].items[0].quantity").entity(Integer.class).isEqualTo(2)
                .path("sellerDashboard.orders[0].items[0].unitPrice").entity(Double.class).isEqualTo(5.5)
                .path("sellerDashboard.orders[1].createdAt").valueIsNull()
                .path("sellerDashboard.products[0].id").entity(String.class).isEqualTo("10")
                .path("sellerDashboard.products[0].price").entity(Double.class).isEqualTo(5.5)
                .path("sellerDashboard.products[0].quantity").entity(Integer.class).isEqualTo(4);
    }

    @Test
    void ordersThisSellerHasAlreadyShippedAreNotPendingFulfilment() {
        when(sellerService.getSellerProfile()).thenReturn(profile(3, 77));
        var mine = List.of(new SellerOrderItemDto(10L, "Plush", 3L, 1, new BigDecimal("5.50")));
        // all CONFIRMED as orders: waiting on this seller, waiting on another seller, and from an older order-service
        when(orderClient.getOrdersBySeller(3L)).thenReturn(List.of(
                new SellerOrderDto(1L, "CONFIRMED", "PENDING", null, mine),
                new SellerOrderDto(2L, "CONFIRMED", "SHIPPED", null, mine),
                new SellerOrderDto(3L, "CONFIRMED", null, null, mine)));
        when(catalogClient.getProductsBySeller(3L)).thenReturn(List.of());

        graphQl.document("{ sellerDashboard { totalRevenue pendingFulfillmentCount orders { fulfillmentStatus } } }")
                .execute().errors().verify()
                .path("sellerDashboard.pendingFulfillmentCount").entity(Integer.class).isEqualTo(2)
                .path("sellerDashboard.totalRevenue").entity(Double.class).isEqualTo(16.5)
                .path("sellerDashboard.orders[1].fulfillmentStatus").entity(String.class).isEqualTo("SHIPPED")
                .path("sellerDashboard.orders[2].fulfillmentStatus").valueIsNull();
    }
}
