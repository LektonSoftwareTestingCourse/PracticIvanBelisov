package com.processing.e2e.tests;

import com.processing.e2e.support.Db;
import com.processing.e2e.support.E2eTest;
import com.processing.e2e.support.Smp;
import io.restassured.response.Response;
import org.testng.annotations.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.testng.Assert.assertEquals;

public class RefundE2eTest extends E2eTest {

    @Test(description = "SC-004: возврат восстанавливает баланс, повтор по тому же rrn не возвращает деньги дважды")
    public void refundRestoresBalanceOnce() {
        String pan = Smp.createCard(10_000, 50_000, 500_000);
        String rrn = Smp.purchase(pan, 1_500).then().statusCode(200).body("status", equalTo("APPROVED"))
                .extract().path("rrn");

        Response refund = Smp.rollback(pan, rrn, 1_500);
        Response repeat = Smp.rollback(pan, rrn, 1_500);

        assertEquals(refund.statusCode(), 200, "[ответ] HTTP-статус возврата");
        assertAmount(refund.jsonPath().getObject("availableBalance", BigDecimal.class), 10_000,
                "[ответ] availableBalance после возврата");
        assertEquals(repeat.statusCode(), 409, "[ответ] HTTP-статус повторного возврата");
        assertEquals(repeat.path("error"), "RollbackAlreadySatisfiedException", "[ответ] error повторного возврата");

        assertAmount(Smp.balance(pan), 10_000, "[состояние] availableBalance");
        List<Db.Reservation> reservations = Db.reservations(pan);
        assertEquals(reservations.size(), 1, "[состояние] число резервов " + reservations);
        assertEquals(reservations.get(0).status(), "ROLLED_BACK", "[состояние] статус резерва");
        assertEquals(Db.rollbackCount(pan), 1L, "[состояние] число записей в reservation_rollbacks");

        await("[след] одно уведомление о возврате").atMost(Smp.TRACE_TIMEOUT)
                .during(Duration.ofSeconds(3))
                .until(() -> Db.notificationCount("CardServiceRollbackEvent", pan) == 1);
    }
}
