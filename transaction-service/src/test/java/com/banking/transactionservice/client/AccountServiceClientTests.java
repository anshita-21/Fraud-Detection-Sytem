package com.banking.transactionservice.client;

import com.banking.transactionservice.dto.AccountSummary;
import com.sun.net.httpserver.HttpServer;
import feign.FeignException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;

//The real Feign client against a tiny HTTP server inside this test
@SpringBootTest(properties = "spring.cloud.openfeign.client.config.account-service.read-timeout=300")
class AccountServiceClientTests {

    private static final HttpServer server = startServer();
    private static final List<String> requests = new CopyOnWriteArrayList<>();
    private static volatile int status;
    private static volatile String contentType;
    private static volatile String body;
    private static volatile long delay;

    @Autowired AccountServiceClient client;

    @DynamicPropertySource
    static void url(DynamicPropertyRegistry registry) {
        registry.add("account.service.url", () -> "http://127.0.0.1:" + server.getAddress().getPort());
    }

    private static HttpServer startServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(task -> {
                Thread thread = new Thread(task);
                thread.setDaemon(true);
                return thread;
            }));
            server.createContext("/", exchange -> {
                requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                try {
                    Thread.sleep(delay);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", contentType);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
            return server;
        }
        catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @BeforeEach
    void setUp() {
        requests.clear();
        answer(200, "text/plain", "ok");
        delay = 0;
    }

    private void answer(int newStatus, String newContentType, String newBody) {
        status = newStatus;
        contentType = newContentType;
        body = newBody;
    }

    @Test
    void sendsAmountAndOperationId() {
        client.deductAccount("012345678901", new BigDecimal("100.00"), "t1:debit");
        client.creditBalance("012345678901", new BigDecimal("100.00"), "t1:refund");
        assertThat(requests.stream().map(request -> request.replace("%3A", ":"))).containsExactly(
                "PUT /api/v1/accounts/012345678901/deduct?amount=100.00&operationId=t1:debit",
                "PUT /api/v1/accounts/012345678901/credit?amount=100.00&operationId=t1:refund");
    }

    @Test
    void readsOnlyTheNeededAccountFields() {
        answer(200, "application/json", "{\"id\":\"x\",\"accountNumber\":\"1\",\"status\":\"ACTIVE\",\"balance\":5.00}");
        assertThat(client.getAccount("1")).isEqualTo(new AccountSummary("1", "ACTIVE"));
    }

    @Test
    void problemJsonIsARefusal() {
        answer(422, "application/problem+json", "{\"code\":\"INSUFFICIENT_BALANCE\",\"detail\":\"Not enough money\"}");
        FeignException e = catchThrowableOfType(FeignException.class, () -> client.deductAccount("1", BigDecimal.ONE, "t1:debit"));
        assertThat(AccountServiceErrors.isRefusal(e)).isTrue();
        assertThat(AccountServiceErrors.toApiException(e, "t1").getCode()).isEqualTo("INSUFFICIENT_BALANCE");
    }

    @Test
    void slowAnswerIsAnUnknownResult() {
        delay = 1500;
        FeignException e = catchThrowableOfType(FeignException.class, () -> client.deductAccount("1", BigDecimal.ONE, "t1:debit"));
        assertThat(e).isNotNull();
        assertThat(AccountServiceErrors.isRefusal(e)).isFalse();
    }
}
