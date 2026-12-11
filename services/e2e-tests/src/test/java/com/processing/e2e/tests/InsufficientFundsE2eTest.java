package com.processing.e2e.tests;

import com.processing.e2e.support.Db;
import com.processing.e2e.support.E2eTest;
import com.processing.e2e.support.Smp;
import io.restassured.response.Response;
import org.testng.annotations.Test;

import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class InsufficientFundsE2eTest extends E2eTest {

    @Test(description = "SC-002: отказ 51 при сумме больше баланса, баланс не изменился, резерв не создан")
    public void purchaseAboveBalanceIsDeclined() {
        String pan = Smp.createCard(1_000, 50_000, 500_000);

        Response response = Smp.purchase(pan, 1_500);

        assertEquals(response.statusCode(), 200, "[ответ] HTTP-статус");
        assertEquals(response.path("status"), "DECLINED", "[ответ] status");
        assertEquals(response.path("responseCode"), "51", "[ответ] responseCode");
        assertEquals(response.path("declineReason"), "INSUFFICIENT_FUNDS", "[ответ] declineReason");
        assertNull(response.path("rrn"), "[ответ] rrn у отказа");
        assertNull(response.path("authCode"), "[ответ] authCode у отказа");

        assertAmount(Smp.balance(pan), 1_000, "[состояние] availableBalance");
        assertTrue(Db.reservations(pan).isEmpty(), "[состояние] резервы по карте " + Db.reservations(pan));
        Db.LimitUsage usage = Db.limitUsage(pan);
        assertAmount(usage.daily(), 0, "[состояние] limit_usage.daily_amount");
        assertAmount(usage.monthly(), 0, "[состояние] limit_usage.monthly_amount");

        await("[след] отказ у логгера").atMost(Smp.TRACE_TIMEOUT)
                .until(() -> Smp.loggedTransactions(pan).size() == 1);
        Map<String, Object> logged = Smp.loggedTransactions(pan).get(0);
        assertEquals(logged.get("status"), "DECLINED", "[след] status у логгера");
        assertEquals(logged.get("declineReason"), "INSUFFICIENT_FUNDS", "[след] declineReason у логгера");
        assertEquals(((Number) logged.get("amount")).longValue(), 1_500L, "[след] amount у логгера");
    }
}
