package com.processing.e2e.tests;

import com.processing.e2e.support.Db;
import com.processing.e2e.support.E2eTest;
import com.processing.e2e.support.Smp;
import io.restassured.response.Response;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;

public class LimitExceededE2eTest extends E2eTest {

    @Test(description = "SC-003: отказ 61 при превышении дневного лимита, баланс и счётчики лимитов не изменились")
    public void purchaseAboveDailyLimitIsDeclined() {
        String pan = Smp.createCard(100_000, 10_000, 100_000);
        String firstRrn = Smp.purchase(pan, 6_000).then().statusCode(200).body("status", equalTo("APPROVED"))
                .extract().path("rrn");

        Response response = Smp.purchase(pan, 5_000);

        assertEquals(response.statusCode(), 200, "[ответ] HTTP-статус");
        assertEquals(response.path("status"), "DECLINED", "[ответ] status");
        assertEquals(response.path("responseCode"), "61", "[ответ] responseCode");
        assertEquals(response.path("declineReason"), "EXCEEDS_AMOUNT_LIMIT", "[ответ] declineReason");
        assertNull(response.path("rrn"), "[ответ] rrn у отказа");

        assertAmount(Smp.balance(pan), 94_000, "[состояние] availableBalance");
        Db.LimitUsage usage = Db.limitUsage(pan);
        assertAmount(usage.daily(), 6_000, "[состояние] limit_usage.daily_amount");
        assertAmount(usage.monthly(), 6_000, "[состояние] limit_usage.monthly_amount");
        List<Db.Reservation> reservations = Db.reservations(pan);
        assertEquals(reservations.size(), 1, "[состояние] число резервов " + reservations);
        assertEquals(reservations.get(0).rrn(), firstRrn, "[состояние] единственный резерв от первой покупки");

        await("[след] обе транзакции у логгера").atMost(Smp.TRACE_TIMEOUT)
                .until(() -> Smp.loggedTransactions(pan).size() == 2);
        Map<String, Object> declined = Smp.loggedTransactions(pan).stream()
                .filter(t -> "DECLINED".equals(t.get("status")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("[след] у логгера нет записи об отказе"));
        assertEquals(declined.get("declineReason"), "EXCEEDS_AMOUNT_LIMIT", "[след] declineReason у логгера");
        assertEquals(((Number) declined.get("amount")).longValue(), 5_000L, "[след] amount у логгера");
    }
}
