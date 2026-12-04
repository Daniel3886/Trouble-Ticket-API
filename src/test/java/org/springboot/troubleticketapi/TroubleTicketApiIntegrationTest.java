package org.springboot.troubleticketapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(
        properties = {
            "spring.flyway.locations=classpath:db/migration,classpath:db/seed",
            "app.security.jwt-secret=" + TroubleTicketApiIntegrationTest.JWT_SECRET
        })
class TroubleTicketApiIntegrationTest {

    static final String JWT_SECRET = "integration-test-secret-at-least-32-bytes";

    // from db/seed/R__demo_services.sql
    static final long ACTIVE_SERVICE = 987654321L;
    static final long INACTIVE_SERVICE = 987654323L;

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17");

    @LocalServerPort
    int port;

    RestTestClient client;

    record NoteJson(String id, String text, String date) {}

    record TicketJson(
            String id, String externalId, Long serviceId, String description, String status, List<NoteJson> notes) {}

    record ErrorJson(String code, String message, String requestId) {}

    @BeforeEach
    void setUp() {
        client = RestTestClient.bindToServer()
                .baseUrl("http://localhost:" + port + "/api/v1/troubleTicket")
                .build();
    }

    @Test
    void tokenWithoutExpShouldReturn401() {
        ErrorJson error = client.get()
                .header("Authorization", bearerWithoutExp())
                .exchange()
                .expectStatus()
                .isUnauthorized()
                .expectBody(ErrorJson.class)
                .returnResult()
                .getResponseBody();

        assertThat(error).extracting(ErrorJson::code).isEqualTo("UNAUTHORIZED");
    }

    @Test
    void expiredTokenShouldReturn401() {
        String expiredToken = bearerExpired();

        ErrorJson error = client.get()
                .header("Authorization", expiredToken)
                .exchange()
                .expectStatus()
                .isUnauthorized()
                .expectBody(ErrorJson.class)
                .returnResult()
                .getResponseBody();

        assertThat(error).extracting(ErrorJson::code).isEqualTo("UNAUTHORIZED");
    }

    @Test
    void createIsIdempotentForSameTenantAndExternalId() {
        // given
        String body = createJson(uniqueExternalId(), ACTIVE_SERVICE);

        // when
        TicketJson first = postTicket(body, 201);
        TicketJson repeated = postTicket(body, 200);

        // then
        assertThat(repeated.id()).isEqualTo(first.id());
        assertThat(repeated.notes()).hasSize(1);
    }

    @Test
    void ticketGoesThroughCreateNoteAndClose() {
        // given
        String id =
                postTicket(createJson(uniqueExternalId(), ACTIVE_SERVICE), 201).id();

        // when
        client.post()
                .uri("/{id}/note", id)
                .header("Authorization", bearer("tenant-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"text\":\"Second note\"}")
                .exchange()
                .expectStatus()
                .isCreated();

        TicketJson closed = client.patch()
                .uri("/{id}", id)
                .header("Authorization", bearer("tenant-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"status\":\"closed\"}")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(TicketJson.class)
                .returnResult()
                .getResponseBody();

        // then
        assertThat(closed).isNotNull();
        SoftAssertions.assertSoftly(softly -> {
            softly.assertThat(closed.id()).isEqualTo(id);
            softly.assertThat(closed.status()).isEqualTo("closed");
            softly.assertThat(closed.notes()).extracting(NoteJson::text).containsExactly("Initial note", "Second note");
        });
    }

    @Test
    void ticketOfAnotherTenantIsNotVisible() {
        // given
        String id =
                postTicket(createJson(uniqueExternalId(), ACTIVE_SERVICE), 201).id();

        // when
        ErrorJson error = client.get()
                .uri("/{id}", id)
                .header("Authorization", bearer("tenant-b"))
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectBody(ErrorJson.class)
                .returnResult()
                .getResponseBody();

        // then
        assertThat(error).extracting(ErrorJson::code).isEqualTo("TROUBLE_TICKET_NOT_FOUND");
    }

    @Test
    void createWithInactiveServiceReturns404() {
        ErrorJson error = client.post()
                .header("Authorization", bearer("tenant-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(createJson(uniqueExternalId(), INACTIVE_SERVICE))
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectBody(ErrorJson.class)
                .returnResult()
                .getResponseBody();

        assertThat(error).extracting(ErrorJson::code).isEqualTo("SERVICE_NOT_FOUND");
    }

    @Test
    void tokenWithoutTenantReturns403() {
        ErrorJson error = client.get()
                .header("Authorization", bearer(null))
                .exchange()
                .expectStatus()
                .isForbidden()
                .expectBody(ErrorJson.class)
                .returnResult()
                .getResponseBody();

        assertThat(error).extracting(ErrorJson::code).isEqualTo("FORBIDDEN");
        assertThat(error).extracting(ErrorJson::message).asString().contains("tenant_id");
    }

    @Test
    void concurrentCreatesWithSameExternalIdCreateExactlyOneTicket() throws Exception {
        // given: 8 requests with the same externalId, released at the same moment
        String body = createJson(uniqueExternalId(), ACTIVE_SERVICE);
        int requests = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> responses = new ArrayList<>();
        List<Integer> statuses = new ArrayList<>();

        // when: close() at the end of the try waits for every submitted request
        try (ExecutorService pool = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                responses.add(pool.submit(() -> {
                    start.await();
                    return client.post()
                            .header("Authorization", bearer("tenant-a"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(body)
                            .exchange()
                            .returnResult(String.class)
                            .getStatus()
                            .value();
                }));
            }
            start.countDown();

            for (Future<Integer> response : responses) {
                statuses.add(response.get(30, TimeUnit.SECONDS));
            }
        }

        assertThat(statuses).containsOnly(201, 200);
        assertThat(statuses).filteredOn(status -> status == 201).hasSize(1);
    }

    @Test
    void readinessProbeIsPublicAndUp() {
        // when, then: no Authorization header
        actuator()
                .get()
                .uri("/health/readiness")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.status")
                .isEqualTo("UP");
    }

    @Test
    void metricsWithoutTokenReturns401() {
        actuator().get().uri("/metrics").exchange().expectStatus().isEqualTo(401);
    }

    private RestTestClient actuator() {
        return RestTestClient.bindToServer()
                .baseUrl("http://localhost:" + port + "/actuator")
                .build();
    }

    private TicketJson postTicket(String body, int expectedStatus) {
        TicketJson ticket = client.post()
                .header("Authorization", bearer("tenant-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange()
                .expectStatus()
                .isEqualTo(HttpStatusCode.valueOf(expectedStatus))
                .expectBody(TicketJson.class)
                .returnResult()
                .getResponseBody();
        assertThat(ticket).as("response body").isNotNull();
        return ticket;
    }

    private static String createJson(String externalId, long serviceId) {
        return """
                {
                "externalId":"%s",
                "serviceId":%d,
                "description":"Router down",
                "status":"new",
                "note":"Initial note"
                }
                """.formatted(externalId, serviceId);
    }

    private static String uniqueExternalId() {
        return "it-" + UUID.randomUUID();
    }

    /** Valid token for the tenant (null: no tenant_id claim), expiring in 5 minutes. */
    private static String bearer(String tenant) {
        return signed(claims(tenant).expirationTime(Date.from(Instant.now().plusSeconds(300))));
    }

    /** Correctly signed tenant-a token without the exp claim. */
    private static String bearerWithoutExp() {
        return signed(claims("tenant-a"));
    }

    /** Correctly signed tenant-a token that expired 5 minutes ago, beyond the 60 s clock-skew tolerance. */
    private static String bearerExpired() {
        return signed(claims("tenant-a").expirationTime(Date.from(Instant.now().minusSeconds(300))));
    }

    private static JWTClaimsSet.Builder claims(String tenant) {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().subject("integration-test");
        if (tenant != null) {
            claims.claim("tenant_id", tenant);
        }
        return claims;
    }

    private static String signed(JWTClaimsSet.Builder claims) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims.build());
            jwt.sign(new MACSigner(JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
            return "Bearer " + jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
