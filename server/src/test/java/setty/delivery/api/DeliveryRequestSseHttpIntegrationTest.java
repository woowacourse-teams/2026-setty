package setty.delivery.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import setty.delivery.application.DeliveryLifecycleService;
import setty.delivery.application.DeliveryRequestsChanged;
import setty.delivery.application.RegisterDeliveryService;
import setty.delivery.domain.DeliveryId;
import setty.delivery.domain.DriverId;
import setty.delivery.domain.OrderId;
import setty.delivery.domain.delivery.DeliveryPoint;
import setty.delivery.domain.delivery.DeliveryRoute;
import setty.delivery.domain.delivery.EstimatedDeliveryFee;
import setty.delivery.domain.delivery.FurnitureInfo;
import setty.global.exception.BusinessException;
import setty.support.MySqlIntegrationTestSupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "setty.delivery.request-sse.max-connections=3"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class DeliveryRequestSseHttpIntegrationTest extends MySqlIntegrationTestSupport {

    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);
    private static final String EVENTS_PATH = "/api/delivery/requests/events";
    private static final String REQUESTS_PATH = "/api/delivery/requests";
    private static final String MEMBER_TOKEN = "sse-http-test-member-token";

    @Autowired
    private Environment environment;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private DeliveryRequestEventStream eventStream;

    @Autowired
    private RegisterDeliveryService registerDeliveryService;

    @Autowired
    private DeliveryLifecycleService lifecycleService;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final List<SseConnection> connections = new ArrayList<>();
    private final Map<Integer, DriverId> driverIds = new HashMap<>();
    private HttpClient client;
    private ExecutorService readers;
    private String baseUrl;

    @BeforeEach
    void setUp() {
        client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(HTTP_TIMEOUT)
                .build();
        readers = Executors.newVirtualThreadPerTaskExecutor();
        baseUrl = "http://127.0.0.1:" + environment.getRequiredProperty("local.server.port");
        assertThat(eventStream.subscriberCount()).isZero();
        jdbcTemplate.update("DELETE FROM delivery");
        jdbcTemplate.update("DELETE FROM delivery_order_decision");
        jdbcTemplate.update("DELETE FROM EVENT_PUBLICATION");
        jdbcTemplate.update("DELETE FROM members WHERE token = ?", MEMBER_TOKEN);
        for (int driver = 1; driver <= 4; driver++) {
            final String loginId = "sse_http_" + driver;
            jdbcTemplate.update("DELETE FROM delivery_member WHERE login_id = ?", loginId);
            jdbcTemplate.update(
                    """
                    INSERT INTO delivery_member (
                        login_id, password, phone_number, license_plate_number,
                        car_type, business_registration_number, token, token_expires_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, TIMESTAMPADD(DAY, 1, UTC_TIMESTAMP(6)))
                    """,
                    loginId, "test-password-hash", "010-0000-000" + driver, "00가000" + driver,
                    "다마스", "000-00-00000", token(driver)
            );
            driverIds.put(driver, new DriverId(jdbcTemplate.queryForObject(
                    "SELECT id FROM delivery_member WHERE token = ?", Long.class, token(driver))));
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            for (final SseConnection connection : connections) {
                connection.close();
            }
        } finally {
            jdbcTemplate.update("DELETE FROM members WHERE token = ?", MEMBER_TOKEN);
            if (client != null) {
                client.shutdownNow();
            }
            if (readers != null) {
                readers.shutdownNow();
            }
        }
        awaitSubscriberCount(0);
        assertThat(readers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void authenticatedSubscriptionStartsAnSseResponseAndCanReadTheList(final CapturedOutput output) throws Exception {
        final SseConnection connection = connect(1);

        assertThat(eventStream.subscriberCount()).isOne();
        assertThat(eventStream.subscriberCount(driverIds.get(1))).isOne();
        final HttpResponse<String> list = get(REQUESTS_PATH, token(1), MediaType.APPLICATION_JSON_VALUE);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(list.body()).isArray()).isTrue();
        assertThat(objectMapper.readTree(list.body()).size()).isZero();

        connection.close();
        awaitSubscriberCount(0);
        await().atMost(HTTP_TIMEOUT).untilAsserted(() ->
                assertThat(output.getOut().lines()).anyMatch(line ->
                        line.contains("delivery_request_sse_http_completed")
                                && line.contains("request_id=" + connection.requestId)));
    }

    @Test
    void driverLimitRejectsBeforeSseAndAllowsReconnectionAfterSocketCleanup() throws Exception {
        final SseConnection first = connect(1);
        final SseConnection second = connect(1);

        assertRejected(token(1), 429, "DRIVER_LIMIT_EXCEEDED");
        assertThat(eventStream.subscriberCount()).isEqualTo(2);
        assertThat(eventStream.subscriberCount(driverIds.get(1))).isEqualTo(2);
        publishChange();
        assertThat(receiveEvent(first)).isEqualTo(DeliveryRequestEventStream.REQUESTS_CHANGED_EVENT);
        assertThat(receiveEvent(second)).isEqualTo(DeliveryRequestEventStream.REQUESTS_CHANGED_EVENT);

        first.close();
        awaitSubscriberCount(1);
        assertThat(eventStream.subscriberCount(driverIds.get(1))).isOne();
        final long deliveryId = registerRequest(94_001L);
        connect(1);

        assertThat(eventStream.subscriberCount(driverIds.get(1))).isEqualTo(2);
        assertLatestList(1, deliveryId);
    }

    @Test
    void totalLimitRejectsBeforeSseAndAllowsAnotherDriverAfterSocketCleanup() throws Exception {
        final SseConnection first = connect(1);
        final SseConnection second = connect(2);
        final SseConnection third = connect(3);

        assertRejected(token(4), 503, "TOTAL_LIMIT_EXCEEDED");
        assertThat(eventStream.subscriberCount()).isEqualTo(3);
        assertThat(eventStream.subscriberCount(driverIds.get(4))).isZero();
        publishChange();
        for (final SseConnection connection : List.of(first, second, third)) {
            assertThat(receiveEvent(connection)).isEqualTo(DeliveryRequestEventStream.REQUESTS_CHANGED_EVENT);
        }

        first.close();
        awaitSubscriberCount(2);
        assertThat(eventStream.subscriberCount(driverIds.get(1))).isZero();
        final long deliveryId = registerRequest(94_002L);
        connect(4);

        assertThat(eventStream.subscriberCount()).isEqualTo(3);
        assertThat(eventStream.subscriberCount(driverIds.get(4))).isOne();
        assertLatestList(4, deliveryId);
    }

    @Test
    void payloadConnectionReceivesEachChangeWithoutReadingTheListAgain() throws Exception {
        final SseConnection payload = connect(1, true);
        final SseConnection legacy = connect(2);

        final long deliveryId = registerRequest(94_003L);
        assertUpserted(receive(payload), deliveryId);

        lifecycleService.accept(new DeliveryId(deliveryId), driverIds.get(3), Instant.now());
        assertRemoved(receive(payload), deliveryId);

        lifecycleService.cancelAssignment(new DeliveryId(deliveryId), driverIds.get(3), Instant.now());
        assertUpserted(receive(payload), deliveryId);

        lifecycleService.cancel(OrderId.from(94_003L), "cancel-sse-payload", Instant.now());
        assertRemoved(receive(payload), deliveryId);

        for (int change = 0; change < 4; change++) {
            assertThat(receive(legacy)).isEqualTo(
                    new SseEvent(DeliveryRequestEventStream.REQUESTS_CHANGED_EVENT, "{}"));
        }
    }

    @Test
    void lastEventMatchesTheDatabaseWhenTwoDriversCompeteForTheSameRequest() throws Exception {
        final SseConnection connection = connect(1, true);
        final long deliveryId = registerRequest(94_004L);
        assertUpserted(receive(connection), deliveryId);
        final AtomicInteger changes = new AtomicInteger();

        final List<Future<?>> drivers = List.of(2, 3).stream().<Future<?>>map(driver -> readers.submit(() -> {
            for (int attempt = 0; attempt < 20; attempt++) {
                if (accept(deliveryId, driver)) {
                    lifecycleService.cancelAssignment(new DeliveryId(deliveryId), driverIds.get(driver), Instant.now());
                    changes.addAndGet(2);
                }
            }
            // 둘 중 하나만 성공해 마지막 상태는 수락됨이다.
            if (accept(deliveryId, driver)) {
                changes.incrementAndGet();
            }
        })).toList();
        for (final Future<?> driver : drivers) {
            driver.get(30, TimeUnit.SECONDS);
        }

        SseEvent last = null;
        for (int change = 0; change < changes.get(); change++) {
            last = receive(connection);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM delivery WHERE id = ?", String.class, deliveryId))
                .isEqualTo("ACCEPTED");
        assertRemoved(last, deliveryId);
    }

    @Test
    void memberTokenIsRejectedWithJsonBeforeSse() throws Exception {
        jdbcTemplate.update("""
                INSERT INTO members (login_id, password, role, phone_number, address, token, token_expires_at)
                VALUES ('sse_http_member', 'test-password-hash', 'MEMBER', '010-0000-0000', '가상 주소', ?,
                        TIMESTAMPADD(DAY, 1, UTC_TIMESTAMP(6)))
                """, MEMBER_TOKEN);

        assertRejected(MEMBER_TOKEN, 401, "INVALID_TOKEN");
        assertThat(eventStream.subscriberCount()).isZero();
    }

    private boolean accept(final long deliveryId, final int driver) {
        try {
            lifecycleService.accept(new DeliveryId(deliveryId), driverIds.get(driver), Instant.now());
            return true;
        } catch (final BusinessException exception) {
            return false;
        }
    }

    // 목록 API의 한 줄과 같은 내용이어야 웹이 다시 조회하지 않고 그대로 쓸 수 있다.
    private void assertUpserted(final SseEvent event, final long deliveryId) throws Exception {
        assertThat(event.name()).isEqualTo(DeliveryRequestEventStream.REQUEST_UPSERTED_EVENT);
        final JsonNode list = objectMapper.readTree(
                get(REQUESTS_PATH, token(1), MediaType.APPLICATION_JSON_VALUE).body());
        assertThat(list.size()).isOne();
        assertThat(list.get(0).path("deliveryId").asLong()).isEqualTo(deliveryId);
        assertThat(objectMapper.readTree(event.data())).isEqualTo(list.get(0));
    }

    private void assertRemoved(final SseEvent event, final long deliveryId) {
        assertThat(event).isEqualTo(new SseEvent(
                DeliveryRequestEventStream.REQUEST_REMOVED_EVENT, "{\"deliveryId\":" + deliveryId + "}"));
    }

    private SseConnection connect(final int driver) throws Exception {
        return connect(driver, false);
    }

    private SseConnection connect(final int driver, final boolean payload) throws Exception {
        final HttpResponse<InputStream> response = client.send(
                request(payload ? EVENTS_PATH + "?payload=true" : EVENTS_PATH, token(driver), MediaType.TEXT_EVENT_STREAM_VALUE),
                HttpResponse.BodyHandlers.ofInputStream());
        final SseConnection connection = new SseConnection(response);
        connections.add(connection);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(MediaType.parseMediaType(response.headers().firstValue("Content-Type").orElseThrow())
                .isCompatibleWith(MediaType.TEXT_EVENT_STREAM)).isTrue();
        assertThat(receiveEvent(connection)).isEqualTo(DeliveryRequestEventStream.CONNECTED_EVENT);
        return connection;
    }

    private void assertRejected(final String token, final int status, final String code) throws Exception {
        // 완결된 JSON 본문까지 제한 시간 안에 받아야 SSE 응답이 시작되지 않았음을 확인할 수 있다.
        final HttpResponse<String> response = get(EVENTS_PATH, token, MediaType.TEXT_EVENT_STREAM_VALUE);
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(MediaType.parseMediaType(response.headers().firstValue("Content-Type").orElseThrow())
                .isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        final JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.isObject()).isTrue();
        assertThat(body.path("code").asString()).isEqualTo(code);
        assertThat(body.path("message").asString()).isNotBlank();
        assertThat(response.body()).doesNotContain("event:", "data:");
    }

    private void assertLatestList(final int driver, final long deliveryId) throws Exception {
        final HttpResponse<String> response = get(REQUESTS_PATH, token(driver), MediaType.APPLICATION_JSON_VALUE);
        assertThat(response.statusCode()).isEqualTo(200);
        final JsonNode body = objectMapper.readTree(response.body());
        assertThat(body.isArray()).isTrue();
        assertThat(body.size()).isOne();
        assertThat(body.get(0).path("deliveryId").asLong()).isEqualTo(deliveryId);
    }

    private HttpResponse<String> get(final String path, final String token, final String accept) throws Exception {
        final Future<HttpResponse<String>> response = client.sendAsync(
                request(path, token, accept), HttpResponse.BodyHandlers.ofString());
        try {
            return response.get(HTTP_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } finally {
            response.cancel(true);
        }
    }

    private HttpRequest request(final String path, final String token, final String accept) {
        return HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(HTTP_TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .header("Accept", accept)
                .GET()
                .build();
    }

    private String receiveEvent(final SseConnection connection) throws Exception {
        return receive(connection).name();
    }

    private SseEvent receive(final SseConnection connection) throws Exception {
        final Future<SseEvent> event = readers.submit(connection::readEvent);
        try {
            return event.get(HTTP_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (final TimeoutException exception) {
            connection.close();
            throw exception;
        } finally {
            event.cancel(true);
        }
    }

    private void awaitSubscriberCount(final int expected) {
        // TCP 종료는 즉시 콜백으로 처리된다고 가정하지 않는다. 실제 전송이 단절을 확인하게 한다.
        await().atMost(HTTP_TIMEOUT).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            publishChange();
            assertThat(eventStream.subscriberCount()).isEqualTo(expected);
        });
        awaitChangesSent();
    }

    // 단절을 확인하려고 보낸 알림이 남아 있다가 다음에 연결한 화면에 섞이지 않게 한다. 전송 스레드는 하나다.
    private void awaitChangesSent() {
        try {
            ((ExecutorService) ReflectionTestUtils.getField(eventStream, "changeSender"))
                    .submit(() -> { }).get(HTTP_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (final Exception exception) {
            throw new AssertionError(exception);
        }
    }

    private void publishChange() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                eventPublisher.publishEvent(new DeliveryRequestsChanged(1L, null, null, null)));
    }

    private long registerRequest(final long orderId) {
        registerDeliveryService.register(
                OrderId.from(orderId),
                FurnitureInfo.of("HTTP 재접속 후 조회할 요청", "CHAIR"),
                DeliveryRoute.of(
                        DeliveryPoint.pickup("서울시 가상구 출발로 1", "010-0000-0001", null, null, null),
                        DeliveryPoint.destination("서울시 가상구 도착로 2", "010-0000-0002", null, null, null)
                ),
                EstimatedDeliveryFee.from(10_000),
                Instant.now()
        );
        return jdbcTemplate.queryForObject("SELECT id FROM delivery WHERE order_id = ?", Long.class, orderId);
    }

    private static String token(final int driver) {
        return "sse-http-test-token-" + driver;
    }

    private record SseEvent(String name, String data) {
    }

    private static final class SseConnection implements AutoCloseable {

        private final InputStream body;
        private final BufferedReader reader;
        private final String requestId;

        private SseConnection(final HttpResponse<InputStream> response) {
            body = response.body();
            reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
            requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
        }

        private SseEvent readEvent() throws IOException {
            String eventName = null;
            String data = null;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() && eventName != null) {
                    return new SseEvent(eventName, data);
                }
                if (line.startsWith("data:")) {
                    data = line.substring("data:".length());
                }
                if (line.startsWith("event:")) {
                    eventName = line.substring("event:".length()).stripLeading();
                }
            }
            throw new IOException("SSE 이벤트를 받기 전에 연결이 종료됐습니다.");
        }

        @Override
        public void close() throws IOException {
            body.close();
        }
    }
}
