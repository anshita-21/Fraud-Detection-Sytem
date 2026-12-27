package com.banking.apigateway;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

/** Asks the configured routes directly, so neither Redis nor the services behind them are needed. */
@SpringBootTest
class GatewayRoutesTests {

    @Autowired
    private RouteLocator routeLocator;
    @Autowired
    private ApplicationContext context;

    @ParameterizedTest
    @CsvSource({
            "POST,/api/v1/accounts,account-service",
            "GET,/api/v1/accounts/000000000001,account-service",
            "GET,/api/v1/accounts/000000000001/balance,account-service",
            "PUT,/api/v1/accounts/000000000001/block,account-service",
            "POST,/api/v1/transactions/transfer,transaction-service",
            "GET,/api/v1/transactions/3f2b0c1e-0000-0000-0000-000000000000,transaction-service",
            "GET,/api/v1/transactions/account/000000000001,transaction-service",
            "POST,/api/v1/transactions/3f2b0c1e/verify?otp=123456,transaction-service",
            "POST,/api/v1/payments/create-order,payment-service",
            "POST,/api/v1/payments/webhook,payment-service"
    })
    void publicPathsAreRouted(String method, String path, String routeId) {
        assertThat(routeOf(method, path)).isEqualTo(routeId);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/accounts/000000000001/deduct?amount=1",
            "/api/v1/accounts/000000000001/credit?amount=1",
            "/api/v1/accounts/000000000001/deduct/?amount=1",
            "/api/v1/accounts/000000000001/credit/?amount=1",
            "/api/v1/accounts/000000000001/%64educt?amount=1",
            "/api/v1/accounts/000000000001/cr%65dit?amount=1",
            "/api/v1/accounts/000000000001%2Fdeduct?amount=1",
            "/api/v1/accounts/000000000001%2fcredit?amount=1",
            "/api/v1/accounts/000000000001%252Fdeduct?amount=1",
            "/api/v1/accounts/000000000001/deduct;x=1?amount=1",
            "/api/v1/accounts/000000000001//deduct?amount=1",
            "/api/v1/accounts/000000000001/balance/../deduct?amount=1",
            "/api/v1/accounts/000000000001/balance%2F..%2Fdeduct?amount=1",
            "/api/v1/accounts/000000000001/DEDUCT?amount=1"
    })
    void moneyMovingPathsAreNotRouted(String path) {
        assertThat(routeOf("PUT", path)).isNull();
        client().put().uri(URI.create(path)).exchange().expectStatus().isNotFound();
    }

    @Test
    void gatewayActuatorEndpointIsNotExposed() {
        client().get().uri("/actuator/gateway/routes").exchange().expectStatus().isNotFound();
        client().get().uri("/actuator/info").exchange().expectStatus().isOk();
    }

    private WebTestClient client() {
        return WebTestClient.bindToApplicationContext(context).build();
    }

    private String routeOf(String method, String path) {
        // URI.create keeps the encoding exactly as written
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.valueOf(method), URI.create(path)));
        return routeLocator.getRoutes()
                .filterWhen(route -> Mono.from(route.getPredicate().apply(exchange)))
                .map(Route::getId)
                .blockFirst();
    }
}
