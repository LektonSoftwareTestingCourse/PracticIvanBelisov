package com.processing.e2e.support;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;

public final class RabbitMq {

    private static final String CONTAINER = "smp-rabbitmq";
    private static final String MANAGEMENT = "http://localhost:15672";

    private RabbitMq() {
    }

    public static void stop() {
        docker("stop", CONTAINER);
    }

    public static void startAndWaitForConsumers() {
        docker("start", CONTAINER);
        await("логгер снова подписан на очередь transaction-log")
                .atMost(Duration.ofSeconds(90))
                .pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions()
                .until(() -> given().baseUri(MANAGEMENT).urlEncodingEnabled(false)
                        .auth().preemptive().basic("smp", "smp")
                        .get("/api/queues/%2F/transaction-log")
                        .then().statusCode(200)
                        .extract().<Integer>path("consumers") > 0);
    }

    private static void docker(String command, String container) {
        try {
            Process process = new ProcessBuilder("docker", command, container).inheritIO().start();
            if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IllegalStateException("docker " + command + " " + container + " failed");
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
