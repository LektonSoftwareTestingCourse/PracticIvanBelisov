package com.processing.e2e.support;

import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;

public final class Smp {

    private static final String GATEWAY = "http://localhost:8080";

    public static final Duration TRACE_TIMEOUT = Duration.ofSeconds(15);

    private Smp() {
    }

    public static void waitForStack() {
        await("Gateway /health отвечает 200")
                .atMost(Duration.ofSeconds(120))
                .pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions()
                .until(() -> given().baseUri(GATEWAY).get("/health").getStatusCode() == 200);
    }

    public static String createCard(long balance, long dailyLimit, long monthlyLimit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bin", "400000");
        body.put("cardholderName", "TEST CLIENT");
        body.put("currencyCode", "643");
        body.put("dailyLimit", dailyLimit);
        body.put("monthlyLimit", monthlyLimit);
        body.put("initialBalance", balance);
        return given().baseUri(GATEWAY).contentType(ContentType.JSON).body(body)
                .when().post("/api/cards")
                .then().statusCode(201)
                .extract().path("pan");
    }

    public static Response purchase(String pan, long amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mti", "0100");
        body.put("stan", digits(6));
        body.put("pan", pan);
        body.put("processingCode", "000000");
        body.put("amount", amount);
        body.put("currencyCode", "643");
        body.put("transmissionDateTime", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        body.put("terminalId", "T" + digits(7));
        body.put("terminalType", "POS");
        body.put("merchantId", "MT" + digits(13));
        body.put("mcc", "5411");
        body.put("acquirerId", "ACQ001");
        return given().baseUri(GATEWAY).contentType(ContentType.JSON).body(body)
                .when().post("/api/transactions");
    }

    public static Response rollback(String pan, String rrn, long amount) {
        Map<String, Object> body = Map.of("rrn", rrn, "pan", pan, "amount", amount);
        return given().baseUri(GATEWAY).contentType(ContentType.JSON).body(body)
                .when().post("/api/cards/{pan}/rollback", pan);
    }

    public static BigDecimal balance(String pan) {
        Object value = given().baseUri(GATEWAY)
                .when().get("/api/cards/{pan}", pan)
                .then().statusCode(200)
                .extract().path("availableBalance");
        return new BigDecimal(value.toString());
    }

    public static List<Map<String, Object>> loggedTransactions(String pan) {
        JsonPath json = given().baseUri(GATEWAY).queryParam("pan", pan)
                .when().get("/api/transactions/search")
                .then().statusCode(200)
                .extract().jsonPath();
        return json.getList("transactions");
    }

    private static String digits(int length) {
        StringBuilder builder = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            builder.append(ThreadLocalRandom.current().nextInt(10));
        }
        return builder.toString();
    }
}
