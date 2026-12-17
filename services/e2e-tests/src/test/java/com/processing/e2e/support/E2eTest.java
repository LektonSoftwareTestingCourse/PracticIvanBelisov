package com.processing.e2e.support;

import org.testng.annotations.BeforeClass;

import java.math.BigDecimal;

import static org.testng.Assert.assertEquals;

public abstract class E2eTest {

    @BeforeClass(alwaysRun = true)
    public void waitForStack() {
        Smp.waitForStack();
    }

    protected static void assertAmount(BigDecimal actual, long expected, String message) {
        assertEquals(actual.stripTrailingZeros().toPlainString(), BigDecimal.valueOf(expected).toPlainString(), message);
    }
}
