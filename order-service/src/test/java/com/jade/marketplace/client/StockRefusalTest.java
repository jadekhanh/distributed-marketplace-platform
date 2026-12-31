package com.jade.marketplace.client;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.jade.marketplace.exception.ProductOutOfStockException;
import com.jade.marketplace.exception.ResourceNotFoundException;
import com.jade.internalauth.InternalAuthProperties;
import com.jade.internalauth.InternalServiceTokens;
import com.sun.net.httpserver.HttpServer;

/** What inventory-service says about stock reaches the buyer; its failures still read as failures. */
class StockRefusalTest {

    @ParameterizedTest
    @CsvSource({ "409,Not enough stock for product id: 3", "404,Product is no longer available: 3", "500," })
    void eachAnswerKeepsItsMeaning(int status, String message) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/inventory/validate", exchange -> {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        try {
            InternalAuthProperties self = new InternalAuthProperties();
            self.setServiceName("order-service");
            self.setSigningKey("test-only-synthetic-internal-key-order-service-0123456789abcdef");
            InventoryServiceClient client = new InventoryServiceClient(WebClient.builder(),
                    new InternalServiceTokens(self, "test-only-synthetic-jwt-signing-key-not-for-deployment"),
                    "http://127.0.0.1:" + server.getAddress().getPort());

            var thrown = assertThatThrownBy(() -> client.validateAvailableStock(3L, 2));
            if (status == 409) {
                thrown.isInstanceOf(ProductOutOfStockException.class).hasMessage(message);
            } else if (status == 404) {
                thrown.isInstanceOf(ResourceNotFoundException.class).hasMessage(message);
            } else {
                thrown.isInstanceOf(WebClientResponseException.class);
            }
        } finally {
            server.stop(0);
        }
    }
}
