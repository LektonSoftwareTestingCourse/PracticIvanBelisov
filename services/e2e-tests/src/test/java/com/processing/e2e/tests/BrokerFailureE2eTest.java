package com.processing.e2e.tests;

import com.processing.e2e.support.Db;
import com.processing.e2e.support.E2eTest;
import com.processing.e2e.support.RabbitMq;
import com.processing.e2e.support.Smp;
import io.restassured.response.Response;
import org.testng.annotations.Test;

import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;

public class BrokerFailureE2eTest extends E2eTest {

    @Test(description = "SC-005: брокер недоступен при публикации, ответ 96, резерв откатан, записи у логгера нет")
    public void purchaseIsRolledBackWhenBrokerIsDown() {
        String pan = Smp.createCard(10_000, 50_000, 500_000);
        RabbitMq.stop();
        Response response;
        try {
            response = Smp.purchase(pan, 1_500);
        } finally {
            RabbitMq.startAndWaitForConsumers();
        }

        assertEquals(response.statusCode(), 200, "[ответ] HTTP-статус");
        assertEquals(response.path("status"), "DECLINED", "[ответ] status");
        assertEquals(response.path("responseCode"), "96", "[ответ] responseCode");
        assertNull(response.path("rrn"), "[ответ] rrn у отказа");

        assertAmount(Smp.balance(pan), 10_000, "[состояние] availableBalance");
        List<Db.Reservation> reservations = Db.reservations(pan);
        assertEquals(reservations.size(), 1, "[состояние] число резервов " + reservations);
        assertEquals(reservations.get(0).status(), "ROLLED_BACK", "[состояние] статус резерва");
        assertEquals(Db.rollbackCount(pan), 1L, "[состояние] число записей в reservation_rollbacks");

        await("[след] у логгера нет записи о транзакции").atMost(Duration.ofSeconds(15))
                .during(Duration.ofSeconds(5))
                .until(() -> Smp.loggedTransactions(pan).isEmpty());
    }
}
