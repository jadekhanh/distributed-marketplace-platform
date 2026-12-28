package com.jade.internalauth.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.reactive.function.client.WebClient;

import com.sun.net.httpserver.HttpServer;

/** The Boot-provided WebClient.Builder against a local stub. */
class RemoteHttpClientTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RemoteHttpClientAutoConfiguration.class,
                    WebClientAutoConfiguration.class))
            .withPropertyValues("remote-http.response-timeout=400ms", "remote-http.pool-acquire-timeout=200ms",
                    "remote-http.max-connections=1");

    private final AtomicInteger hits = new AtomicInteger();
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;
    private String base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/slow") || path.equals("/internal/inventory/validate")) {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            int status = path.equals("/missing") ? 404 : path.equals("/broken") ? 503 : 200;
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    private static String get(WebClient client, String path) {
        return client.get().uri(path).retrieve().bodyToMono(String.class).block(Duration.ofSeconds(8));
    }

    private void with(java.util.function.Consumer<WebClient> test) {
        context.run(c -> test.accept(c.getBean(WebClient.Builder.class).clone().baseUrl(base).build()));
    }

    private static RemoteFailure classified(Throwable failure) {
        return RemoteFailure.classify(failure).orElseThrow(() -> new AssertionError("unclassified", failure));
    }

    @Test
    void successfulResponseIsReturned() {
        with(client -> assertThat(get(client, "/fast")).isEqualTo("ok"));
    }

    @Test
    void slowReadTimesOutWithoutARetry() {
        with(client -> {
            long start = System.nanoTime();
            Throwable failure = catchThrowable(() -> get(client, "/slow"));
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
            assertThat(classified(failure)).isEqualTo(RemoteFailure.TIMEOUT);
            assertThat(hits).hasValue(1);
        });
    }

    @Test
    void slowWriteHasAnUnknownOutcomeAndIsSentOnce() {
        with(client -> {
            Throwable failure = catchThrowable(() -> client.post().uri("/slow").retrieve().toBodilessEntity()
                    .block(Duration.ofSeconds(8)));
            assertThat(classified(failure)).isEqualTo(RemoteFailure.OUTCOME_UNKNOWN);
            assertThat(hits).hasValue(1);
        });
    }

    @Test
    void slowStockValidationIsAReadNotAnUnknownWrite() {
        with(client -> {
            Throwable failure = catchThrowable(() -> client.post().uri("/internal/inventory/validate").retrieve()
                    .toBodilessEntity().block(Duration.ofSeconds(8)));
            assertThat(classified(failure)).isEqualTo(RemoteFailure.TIMEOUT);
        });
    }

    @Test
    void refusedConnectionIsReportedAsNeverSent() throws IOException {
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        base = "http://127.0.0.1:" + closed;
        with(client -> {
            Throwable failure = catchThrowable(() -> client.post().uri("/x").retrieve().toBodilessEntity()
                    .block(Duration.ofSeconds(8)));
            assertThat(classified(failure)).isEqualTo(RemoteFailure.CONNECT_FAILED);
        });
    }

    @Test
    void exhaustedPoolFailsQuicklyAndSendsNothing() {
        context.withPropertyValues("remote-http.response-timeout=5s").run(c -> {
            WebClient client = c.getBean(WebClient.Builder.class).clone().baseUrl(base).build();
            client.get().uri("/slow").retrieve().bodyToMono(String.class).subscribe(x -> {
            }, e -> {
            });
            while (hits.get() == 0) {
                Thread.sleep(10);
            }
            Throwable failure = catchThrowable(() -> get(client, "/fast"));
            assertThat(classified(failure)).isEqualTo(RemoteFailure.CONNECT_FAILED);
            assertThat(hits).hasValue(1);
        });
    }

    @Test
    void rejectionAndOutageAreDifferent() {
        with(client -> {
            assertThat(classified(catchThrowable(() -> get(client, "/missing")))).isEqualTo(RemoteFailure.REJECTED);
            assertThat(classified(catchThrowable(() -> get(client, "/broken")))).isEqualTo(RemoteFailure.UNAVAILABLE);
        });
    }

    @Test
    void localFailuresAreNotClassified() {
        assertThat(RemoteFailure.classify(new IllegalStateException("local"))).isEmpty();
    }

    @Test
    void zeroTimeoutIsRefusedAtStartup() {
        context.withPropertyValues("remote-http.connect-timeout=0s")
                .run(c -> assertThat(c).hasFailed());
    }
}
