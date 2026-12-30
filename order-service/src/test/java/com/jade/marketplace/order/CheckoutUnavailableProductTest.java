package com.jade.marketplace.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.jade.internalauth.InternalAuthProperties;
import com.jade.internalauth.InternalServiceTokens;
import com.jade.marketplace.client.CartServiceClient;
import com.jade.marketplace.exception.ValidationException;
import com.sun.net.httpserver.HttpServer;

/** What checkout tells the buyer when cart-service refuses the cart. cart-service is a loopback stub. */
class CheckoutUnavailableProductTest {

    private HttpServer cart;
    private volatile int status;
    private CartServiceClient client;

    @BeforeEach
    void start() throws IOException {
        cart = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        cart.createContext("/", exchange -> {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        cart.start();
        InternalAuthProperties properties = new InternalAuthProperties();
        properties.setServiceName("order-service");
        properties.setSigningKey("test-only-synthetic-internal-key-order-service-0123456789abcdef");
        client = new CartServiceClient(WebClient.builder(),
                new InternalServiceTokens(properties, "test-only-synthetic-jwt-signing-key-not-for-deployment"),
                "http://127.0.0.1:" + cart.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        cart.stop(0);
    }

    @Test
    void aConflictMeansAProductCanNoLongerBeBought() {
        status = 409;
        assertThatThrownBy(client::getMyCart).isInstanceOf(ValidationException.class)
                .hasMessage("A product in your cart is no longer available. Remove it and try again.")
                .hasNoCause(); // a remote cause would be reported as a refused call instead
    }

    @Test
    void anOutageIsNotReportedAsAnUnavailableProduct() {
        status = 500;
        assertThat(org.assertj.core.api.Assertions.catchThrowable(client::getMyCart))
                .isInstanceOf(WebClientResponseException.class);
    }
}
