package com.example.consistency.integration;

import com.example.consistency.MemberEventConsistencyApplication;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MvpLiveInfrastructureIT {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_RESPONSE =
            new ParameterizedTypeReference<>() {
            };

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @Container
    static final GenericContainer<?> rabbitmq = new GenericContainer<>("rabbitmq:3.13-management-alpine")
            .withExposedPorts(5672);

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    ApplicationContext application;

    @Autowired
    JdbcTemplate database;

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.rabbitmq.host", rabbitmq::getHost);
        registry.add("spring.rabbitmq.port", () -> rabbitmq.getMappedPort(5672));
        registry.add("spring.rabbitmq.username", () -> "guest");
        registry.add("spring.rabbitmq.password", () -> "guest");
    }

    @Test
    void rabbitMqCouponCampaignRouteRunsOnlyWhenLiveDependenciesAreHealthy() {
        ResponseEntity<Map<String, Object>> health = rest.exchange(
                url("/actuator/health"),
                HttpMethod.GET,
                null,
                MAP_RESPONSE
        );

        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(health.getBody()).containsEntry("status", "UP");

        ResponseEntity<Map<String, Object>> response = runCampaign(port, 94004, 8, 0);
        assertCampaignRun(response, 8, 3, 5, 0);
        assertThat(number(response, "queueLagMsP95")).isGreaterThanOrEqualTo(0L);
        assertThat(number(response, "rabbitMqAcceptedLatencyMs")).isGreaterThanOrEqualTo(0L);
        assertThat(number(response, "rabbitMqCompletionLatencyMs"))
                .isGreaterThanOrEqualTo(number(response, "rabbitMqAcceptedLatencyMs"));
    }

    @Test
    void instancesSharingRabbitMqCompleteTheirOwnRequestsAndKeepRetryAndDlqCounts() {
        seedCampaign(94005, 8);
        seedCampaign(94006, 3);

        try (var second = new SpringApplicationBuilder(MemberEventConsistencyApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.data.redis.host=" + redis.getHost(),
                "--spring.data.redis.port=" + redis.getMappedPort(6379),
                "--spring.rabbitmq.host=" + rabbitmq.getHost(),
                "--spring.rabbitmq.port=" + rabbitmq.getMappedPort(5672),
                "--spring.rabbitmq.username=guest",
                "--spring.rabbitmq.password=guest"
        )) {
            int secondPort = ((WebServerApplicationContext) second).getWebServer().getPort();
            assertThat(activeCommandQueue(application)).isNotEqualTo(activeCommandQueue(second));

            assertCampaignRun(runCampaign(port, 94005, 8, 0), 8, 3, 5, 0);
            assertCampaignRun(runCampaign(secondPort, 94006, 3, 1), 3, 2, 0, 1);
            // Reusing the same members still cannot issue duplicates while one coupon remains.
            assertCampaignRun(runCampaign(secondPort, 94006, 3, 1), 3, 0, 2, 1);

            assertThat(database.queryForObject(
                    "select count(*) from coupon_issues where campaign_id = ?", Long.class, 94005)).isEqualTo(3);
            assertThat(database.queryForObject(
                    "select count(*) from coupon_issues where campaign_id = ?", Long.class, 94006)).isEqualTo(2);
        }
    }

    private static String activeCommandQueue(ApplicationContext context) {
        String queueName = context.getBean("couponCampaignIssueCommandQueue", Queue.class).getName();
        var queueInfo = context.getBean(AmqpAdmin.class).getQueueInfo(queueName);
        assertThat(queueInfo).isNotNull();
        assertThat(queueInfo.getConsumerCount()).isEqualTo(1);
        return queueName;
    }

    private void seedCampaign(long campaignId, int requestCount) {
        database.update("insert into coupon_campaigns (id, code, capacity, status) values (?, ?, 3, 'ACTIVE')",
                campaignId, "RABBITMQ-MULTI-" + campaignId);
        database.update("""
                insert into members (id, email, status)
                select member_id, 'rabbitmq-multi-' || member_id || '@local.test', 'ACTIVE'
                from generate_series(?, ?) as ids(member_id)
                """, campaignId * 100_000 + 1, campaignId * 100_000 + requestCount);
    }

    private ResponseEntity<Map<String, Object>> runCampaign(int targetPort, long campaignId, int requestCount, int dlqCount) {
        return rest.exchange(
                "http://localhost:" + targetPort + "/api/scenarios/coupon-campaign-issue/runs",
                HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "campaignId", campaignId,
                        "strategy", "RABBITMQ_DB_GUARD",
                        "capacity", 3,
                        "requestCount", requestCount,
                        "transientRetryCount", 1,
                        "dlqCount", dlqCount
                )),
                MAP_RESPONSE
        );
    }

    private static void assertCampaignRun(
            ResponseEntity<Map<String, Object>> response, long requests, long issued, long rejected, long dlq
    ) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody())
                .containsEntry("scenario", "COUPON_CAMPAIGN_ISSUE")
                .containsEntry("strategy", "RABBITMQ_DB_GUARD")
                .containsEntry("invariantPassed", true);
        assertThat(number(response, "acceptedCount")).isEqualTo(requests);
        assertThat(number(response, "completedCount")).isEqualTo(requests);
        assertThat(number(response, "couponIssuedCount")).isEqualTo(issued);
        assertThat(number(response, "overIssueCount")).isZero();
        assertThat(number(response, "rejectedCount")).isEqualTo(rejected);
        assertThat(number(response, "rabbitMqLaneCount")).isEqualTo(1L);
        assertThat(number(response, "queueRetryCount")).isEqualTo(1L);
        assertThat(number(response, "dlqCount")).isEqualTo(dlq);
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private static long number(ResponseEntity<Map<String, Object>> response, String field) {
        Object value = response.getBody().get(field);
        assertThat(value).isInstanceOf(Number.class);
        return ((Number) value).longValue();
    }
}
