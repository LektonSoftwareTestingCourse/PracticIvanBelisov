package com.processing.integration;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.common.dto.cardmanagement.CardModel;
import com.processing.common.dto.cardmanagement.CreateCardRequest;
import com.rabbitmq.client.ConnectionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.math.BigDecimal;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@ExtendWith(TransactionChainIT.NetworkLifecycle.class)
@Testcontainers
class TransactionChainIT {

    private static final String TEST_USER = "integration";
    private static final String TEST_PASSWORD = "integration";
    private static final String BIN = "400000";
    private static final String BIN_LOOKUP_PATH = "/api/bin/" + BIN;
    private static final String FEE_PATH = "/api/simulator/merchant/fee";
    private static final String CARD_DB = "card_management";
    private static final String AUTH_DB = "authorization";
    private static final String LOGGER_DB = "transaction_logger";
    private static final String TRANSACTION_EXCHANGE = "smp.transactions";
    private static final String TRANSACTION_ROUTING_KEY = "transaction.log";
    private static final int HTTP_PORT = 8080;
    private static final int AMQP_PORT = 5672;
    private static final BigDecimal AMOUNT = BigDecimal.valueOf(1_250);
    private static final BigDecimal FEE = BigDecimal.valueOf(37);
    private static final BigDecimal INITIAL_BALANCE = BigDecimal.valueOf(100_000);

    private static final Network NETWORK = Network.newNetwork();

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres")
            .withUsername(TEST_USER)
            .withPassword(TEST_PASSWORD)
            .withCopyFileToContainer(MountableFile.forClasspathResource("create-databases.sql"),
                    "/docker-entrypoint-initdb.d/10-practice6.sql");

    @Container
    private static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:3.13-management")
            .withNetwork(NETWORK)
            .withNetworkAliases("rabbitmq")
            .withExposedPorts(AMQP_PORT)
            .withEnv("RABBITMQ_DEFAULT_USER", TEST_USER)
            .withEnv("RABBITMQ_DEFAULT_PASS", TEST_PASSWORD)
            .waitingFor(Wait.forLogMessage(".*Server startup complete.*\\n", 1));

    @Container
    private static final GenericContainer<?> WIREMOCK = javaContainer("wiremock")
            .withCopyFileToContainer(MountableFile.forHostPath(wireMockJar()), "/tmp/wiremock.jar")
            .withCommand("-jar", "/tmp/wiremock.jar", "--port", String.valueOf(HTTP_PORT))
            .waitingFor(Wait.forHttp("/__admin/mappings").forPort(HTTP_PORT));

    @Container
    private static final GenericContainer<?> CARDS = withRabbit(withDatabase(service("card-management"), CARD_DB));

    @Container
    private static final GenericContainer<?> AUTHORIZATION = withDatabase(service("authorization"), AUTH_DB)
            .dependsOn(CARDS, WIREMOCK)
            .withEnv("CARD_MGMT_URL", "http://card-management:8080")
            .withEnv("BIN_LOOKUP_URL", "http://wiremock:8080");

    @Container
    private static final GenericContainer<?> LOGGER = withRabbit(withDatabase(service("transaction-logger"), LOGGER_DB))
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true");

    @Container
    private static final GenericContainer<?> SWITCH = withRabbit(service("switch"))
            .dependsOn(AUTHORIZATION, LOGGER, WIREMOCK)
            .withEnv("AUTH_URL", "http://authorization:8080")
            .withEnv("LOGGER_URL", "http://transaction-logger:8080")
            .withEnv("MERCHANT_URL", "http://wiremock:8080");

    private static JdbcTemplate cardsDb;
    private static JdbcTemplate authDb;
    private static JdbcTemplate loggerDb;
    private static WireMock wireMock;

    @BeforeAll
    static void initClients() {
        cardsDb = database(CARD_DB);
        authDb = database(AUTH_DB);
        loggerDb = database(LOGGER_DB);
        wireMock = new WireMock(WIREMOCK.getHost(), WIREMOCK.getMappedPort(HTTP_PORT));
    }

    @BeforeEach
    void clearDatabasesQueuesAndStubs() throws Exception {
        cardsDb.execute("TRUNCATE cards, reservations, outbox_event RESTART IDENTITY CASCADE");
        authDb.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE");
        loggerDb.execute("TRUNCATE transactions RESTART IDENTITY CASCADE");

        try (var connection = rabbitConnectionFactory().newConnection(); var channel = connection.createChannel()) {
            for (String queue : new String[]{"transaction-log", "transaction-log-dlq",
                    "card-notifications", "card-notifications-dlq"}) {
                channel.queuePurge(queue);
            }
        }

        wireMock.resetMappings();
        wireMock.resetRequests();
    }

    @Test
    void approvesTransactionAndPersistsItsEffectsInAllThreeDatabases() throws Exception {
        CardModel card = createCard();
        String stan = String.format(Locale.ROOT, "%06d", ThreadLocalRandom.current().nextInt(1_000_000));
        Instant sentAt = Instant.now();
        stubUnmanagedServices(stan, card.pan());
        var request = new AuthorizationRequest("0100", stan, card.pan(), "000000", AMOUNT, "643", sentAt,
                "TERM0001", "POS", "MERCH0000000002", "5045", "ACQ002", null);

        AuthorizationResponse response = routeAndVerifyBrokerPublication(request);
        assertThat(response.responseCode()).isEqualTo("00");
        assertThat(response.stan()).isEqualTo(stan);
        String rrn = response.rrn();
        assertThat(rrn).matches("\\d{12}");

        assertLimitUsage(card.pan(), sentAt);
        assertReservation(card.pan(), rrn);
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS)
                .untilAsserted(() -> assertLoggedTransaction(rrn, request));
        wireMock.verifyThat(1, getRequestedFor(WireMock.urlEqualTo(BIN_LOOKUP_PATH)));
        wireMock.verifyThat(1, postRequestedFor(WireMock.urlEqualTo(FEE_PATH)));
    }

    private AuthorizationResponse routeAndVerifyBrokerPublication(AuthorizationRequest request) throws Exception {
        try (var connection = rabbitConnectionFactory().newConnection(); var channel = connection.createChannel()) {
            String observerQueue = channel.queueDeclare().getQueue();
            channel.queueBind(observerQueue, TRANSACTION_EXCHANGE, TRANSACTION_ROUTING_KEY);

            var result = http(SWITCH).post().uri("/api/internal/route").contentType(MediaType.APPLICATION_JSON)
                    .body(request).retrieve().toEntity(AuthorizationResponse.class);
            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            AuthorizationResponse response = result.getBody();
            assertThat(response).isNotNull();
            assertThat(response.status()).isEqualTo("APPROVED");

            var published = await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS)
                    .until(() -> channel.basicGet(observerQueue, true), message -> message != null);
            assertThat(published.getEnvelope().getExchange()).isEqualTo(TRANSACTION_EXCHANGE);
            assertThat(published.getEnvelope().getRoutingKey()).isEqualTo(TRANSACTION_ROUTING_KEY);
            assertThat(published.getBody()).isNotEmpty();
            return response;
        }
    }

    private CardModel createCard() {
        var request = new CreateCardRequest(BIN, "INTEGRATION CARD", "643",
                BigDecimal.valueOf(10_000), BigDecimal.valueOf(100_000), INITIAL_BALANCE);
        var response = http(CARDS).post().uri("/api/cards").contentType(MediaType.APPLICATION_JSON)
                .body(request).retrieve().toEntity(CardModel.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).isNotNull();
        return response.getBody();
    }

    private void stubUnmanagedServices(String stan, String pan) {
        wireMock.register(get(BIN_LOOKUP_PATH).willReturn(okJson("""
                {"bin":"400000","issuerId":"ISS001","issuerName":"Integration Bank"}
                """)));
        wireMock.register(post(FEE_PATH)
                .withRequestBody(matchingJsonPath("$.stan", equalTo(stan)))
                .withRequestBody(matchingJsonPath("$.pan", equalTo(pan)))
                .withRequestBody(matchingJsonPath("$.amount", equalTo(AMOUNT.toPlainString())))
                .willReturn(okJson("{\"acquirerFee\":" + FEE.toPlainString() + "}")));
    }

    private void assertLimitUsage(String pan, Instant sentAt) {
        var rows = authDb.queryForList("SELECT daily_amount, monthly_amount FROM limit_usage WHERE pan = ? AND usage_date = ?",
                pan, sentAt.atOffset(ZoneOffset.UTC).toLocalDate());
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat((BigDecimal) row.get("daily_amount")).isEqualByComparingTo(AMOUNT);
            assertThat((BigDecimal) row.get("monthly_amount")).isEqualByComparingTo(AMOUNT);
        });
    }

    private void assertReservation(String pan, String rrn) {
        var rows = cardsDb.queryForList("SELECT reservation_amount, status FROM reservations WHERE pan = ? AND rrn = ?",
                pan, rrn);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat((BigDecimal) row.get("reservation_amount")).isEqualByComparingTo(AMOUNT);
            assertThat(row.get("status")).isEqualTo("RESERVED");
        });
        assertThat(cardsDb.queryForObject("SELECT available_balance FROM cards WHERE pan = ?", BigDecimal.class, pan))
                .isEqualByComparingTo(INITIAL_BALANCE.subtract(AMOUNT));
    }

    private void assertLoggedTransaction(String rrn, AuthorizationRequest request) {
        var rows = loggerDb.queryForList("SELECT stan, pan, amount, status, acquiring_fee FROM transactions WHERE rrn = ?",
                rrn);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.get("stan")).isEqualTo(request.stan());
            assertThat(row.get("pan")).isEqualTo(request.pan());
            assertThat(row.get("status")).isEqualTo("APPROVED");
            assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo(AMOUNT);
            assertThat((BigDecimal) row.get("acquiring_fee")).isEqualByComparingTo(FEE);
        });
    }

    private static JdbcTemplate database(String name) {
        String url = "jdbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432), name);
        return new JdbcTemplate(new DriverManagerDataSource(url, TEST_USER, TEST_PASSWORD));
    }

    private static ConnectionFactory rabbitConnectionFactory() {
        var factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getMappedPort(AMQP_PORT));
        factory.setUsername(TEST_USER);
        factory.setPassword(TEST_PASSWORD);
        return factory;
    }

    private static RestClient http(GenericContainer<?> service) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(15));
        return RestClient.builder().requestFactory(factory)
                .baseUrl("http://%s:%d".formatted(service.getHost(), service.getMappedPort(HTTP_PORT))).build();
    }

    private static GenericContainer<?> service(String name) {
        String version = System.getProperty("practice6.serviceVersion", "1.0.0");
        Path jar = Path.of("..", name, "target", name + "-" + version + ".jar");
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException(
                    "Service JAR not found: " + jar.toAbsolutePath()
                            + ". Run 'mvn -f services/pom.xml -Pintegration-tests verify' first.");
        }
        return javaContainer(name)
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/tmp/service.jar")
                .withEnv("SERVER_PORT", String.valueOf(HTTP_PORT))
                .withEnv("PORT", String.valueOf(HTTP_PORT))
                .withCommand("-jar", "/tmp/service.jar")
                .waitingFor(Wait.forHttp("/actuator/health").forPort(HTTP_PORT)
                        .withStartupTimeout(Duration.ofMinutes(2)));
    }

    private static GenericContainer<?> javaContainer(String alias) {
        String image = System.getProperty("practice6.runtimeImage", "eclipse-temurin:21-jre");
        return new GenericContainer<>(image)
                .withNetwork(NETWORK)
                .withNetworkAliases(alias)
                .withExposedPorts(HTTP_PORT)
                .withCreateContainerCmdModifier(command -> command.withEntrypoint("java"));
    }

    private static GenericContainer<?> withDatabase(GenericContainer<?> container, String name) {
        return container.dependsOn(POSTGRES)
                .withEnv("POSTGRES_HOST", "postgres")
                .withEnv("POSTGRES_DB", name)
                .withEnv("POSTGRES_USER", TEST_USER)
                .withEnv("POSTGRES_PASSWORD", TEST_PASSWORD);
    }

    private static GenericContainer<?> withRabbit(GenericContainer<?> container) {
        return container.dependsOn(RABBIT)
                .withEnv("SPRING_RABBITMQ_HOST", "rabbitmq")
                .withEnv("SPRING_RABBITMQ_USERNAME", TEST_USER)
                .withEnv("SPRING_RABBITMQ_PASSWORD", TEST_PASSWORD);
    }

    private static Path wireMockJar() {
        try {
            return Path.of(WireMockServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Cannot locate the WireMock standalone JAR", e);
        }
    }

    static class NetworkLifecycle implements BeforeAllCallback {

        @Override
        public void beforeAll(ExtensionContext context) {
            context.getStore(ExtensionContext.Namespace.create(TransactionChainIT.class))
                    .put("network", (ExtensionContext.Store.CloseableResource) NETWORK::close);
        }
    }
}
