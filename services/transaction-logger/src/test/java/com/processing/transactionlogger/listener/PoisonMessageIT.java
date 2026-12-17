package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.ContainerCustomizer;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;

import static com.processing.transactionlogger.config.RabbitMQConfig.DLQ_QUEUE;
import static com.processing.transactionlogger.config.RabbitMQConfig.QUEUE;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PoisonMessageIT.TestRabbitConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class PoisonMessageIT {

    private static final String RABBIT_USER = "integration";
    private static final String RABBIT_PASS = "integration";

    @Container
    @ServiceConnection
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    private static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:3.13-management")
            .withExposedPorts(5672)
            .withEnv("RABBITMQ_DEFAULT_USER", RABBIT_USER)
            .withEnv("RABBITMQ_DEFAULT_PASS", RABBIT_PASS)
            .waitingFor(Wait.forLogMessage(".*Server startup complete.*\\n", 1));

    @Autowired
    private AmqpAdmin rabbitAdmin;

    @Autowired
    private RabbitTemplate rabbit;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DeliveryTrace deliveryTrace;

    @DynamicPropertySource
    static void rabbitProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
        registry.add("spring.rabbitmq.username", () -> RABBIT_USER);
        registry.add("spring.rabbitmq.password", () -> RABBIT_PASS);
    }

    @BeforeEach
    void clearDatabaseAndQueues() {
        jdbc.execute("TRUNCATE transactions RESTART IDENTITY CASCADE");
        rabbitAdmin.purgeQueue(QUEUE);
        rabbitAdmin.purgeQueue(DLQ_QUEUE);
        deliveryTrace.deliveries.clear();
    }

    @Test
    void rejectsPoisonMessageAndProcessesNextTransaction() {
        byte[] brokenJson = "{\"stan\":".getBytes(StandardCharsets.UTF_8);
        String poisonId = UUID.randomUUID().toString();
        TransactionRequest valid = newTransaction();

        rabbit.send(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, MessageBuilder.withBody(brokenJson)
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setMessageId(poisonId)
                .build());

        Message deadLetter = await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS)
                .until(() -> rabbit.receive(DLQ_QUEUE), message -> message != null);
        assertThat(deadLetter.getBody()).isEqualTo(brokenJson);
        assertThat(deadLetter.getMessageProperties().getMessageId()).isEqualTo(poisonId);
        assertThat(deadLetter.getMessageProperties().getXDeathHeader()).singleElement().satisfies(death -> {
            assertThat(death.get("queue").toString()).isEqualTo(QUEUE);
            assertThat(death.get("reason").toString()).isEqualTo("rejected");
            assertThat(((Number) death.get("count")).longValue()).isEqualTo(1);
        });
        assertThat(rabbitAdmin.getQueueInfo(QUEUE).getMessageCount()).isZero();

        rabbit.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, valid);

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForList("SELECT rrn FROM transactions WHERE id = ?", String.class, valid.id()))
                        .containsExactly(valid.rrn()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transactions", Long.class)).isEqualTo(1L);
        assertThat(rabbitAdmin.getQueueInfo(QUEUE).getMessageCount()).isZero();
        assertThat(rabbit.receive(DLQ_QUEUE)).isNull();
        assertThat(deliveryTrace.deliveries).filteredOn(delivery -> poisonId.equals(delivery.messageId()))
                .containsExactly(new Delivery(poisonId, false));
    }

    private record Delivery(String messageId, boolean redelivered) {
    }

    static class DeliveryTrace {

        private final ConcurrentLinkedQueue<Delivery> deliveries = new ConcurrentLinkedQueue<>();

        Message record(Message message) {
            var properties = message.getMessageProperties();
            deliveries.add(new Delivery(properties.getMessageId(), Boolean.TRUE.equals(properties.getRedelivered())));
            return message;
        }
    }

    private TransactionRequest newTransaction() {
        var random = ThreadLocalRandom.current();
        String stan = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        String rrn = String.format(Locale.ROOT, "%012d", random.nextLong(1_000_000_000_000L));
        String pan = String.format(Locale.ROOT, "400000%010d", random.nextLong(10_000_000_000L));
        Instant now = Instant.now();
        return new TransactionRequest(UUID.randomUUID(), "0100", stan, rrn, pan, "000000",
                BigDecimal.valueOf(250), "643", "TERM0001", "POS", "MERCH0000000002", "5045",
                "ACQ002", "ISS001", BigDecimal.ONE, TransactionStatus.APPROVED, null, "654321", 10, now, now);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestRabbitConfig {

        @Bean
        DeliveryTrace deliveryTrace() {
            return new DeliveryTrace();
        }

        @Bean
        ContainerCustomizer<SimpleMessageListenerContainer> traceDeliveries(DeliveryTrace trace) {
            return container -> container.addAfterReceivePostProcessors(trace::record);
        }

        @Bean
        DirectExchange testDeadLetterExchange() {
            return new DirectExchange(RabbitMQConfig.DLX_EXCHANGE, true, false);
        }

        @Bean
        Queue testDeadLetterQueue() {
            return QueueBuilder.durable(DLQ_QUEUE).ttl(60_000).build();
        }

        @Bean
        Binding testDeadLetterBinding(@Qualifier("testDeadLetterQueue") Queue queue, DirectExchange exchange) {
            return BindingBuilder.bind(queue).to(exchange).with(RabbitMQConfig.DLQ_ROUTING_KEY);
        }

        @Bean
        SimpleMessageConverter transactionMessageConverter() {
            var converter = new SimpleMessageConverter();
            converter.addAllowedListPatterns(
                    "com.processing.common.*", "java.lang.*", "java.math.*", "java.time.*", "java.util.*");
            return converter;
        }
    }
}
