package com.processing.e2e.tests;

import com.processing.e2e.support.Db;
import com.processing.e2e.support.E2eTest;
import com.processing.e2e.support.Smp;
import io.restassured.response.Response;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

public class PurchaseApprovedE2eTest extends E2eTest {

    @Test(description = "SC-001: покупка одобрена, списано ровно на сумму, транзакция у логгера")
    public void purchaseIsApproved() {
        String pan = Smp.createCard(10_000, 50_000, 500_000);

        Response response = Smp.purchase(pan, 1_500);

        assertEquals(response.statusCode(), 200, "[ответ] HTTP-статус");
        assertEquals(response.path("status"), "APPROVED", "[ответ] status");
        assertEquals(response.path("responseCode"), "00", "[ответ] responseCode");
        String rrn = response.path("rrn");
        assertTrue(rrn != null && rrn.matches("\\d{12}"), "[ответ] rrn из 12 цифр, получили " + rrn);
        assertNotNull(response.path("authCode"), "[ответ] authCode");

        assertAmount(Smp.balance(pan), 8_500, "[состояние] availableBalance");
        List<Db.Reservation> reservations = Db.reservations(pan);
        assertEquals(reservations.size(), 1, "[состояние] число резервов " + reservations);
        assertEquals(reservations.get(0).rrn(), rrn, "[состояние] rrn резерва");
        assertEquals(reservations.get(0).status(), "RESERVED", "[состояние] статус резерва");
        assertAmount(reservations.get(0).amount(), 1_500, "[состояние] сумма резерва");
        Db.LimitUsage usage = Db.limitUsage(pan);
        assertAmount(usage.daily(), 1_500, "[состояние] limit_usage.daily_amount");
        assertAmount(usage.monthly(), 1_500, "[состояние] limit_usage.monthly_amount");

        await("[след] транзакция у логгера").atMost(Smp.TRACE_TIMEOUT)
                .until(() -> Smp.loggedTransactions(pan).size() == 1);
        Map<String, Object> logged = Smp.loggedTransactions(pan).get(0);
        assertEquals(logged.get("rrn"), rrn, "[след] rrn у логгера");
        assertEquals(logged.get("status"), "APPROVED", "[след] status у логгера");
        assertEquals(((Number) logged.get("amount")).longValue(), 1_500L, "[след] amount у логгера");
        await("[след] уведомление о резерве").atMost(Smp.TRACE_TIMEOUT)
                .until(() -> Db.notificationCount("CardServiceReserveEvent", pan) == 1);
    }
}
