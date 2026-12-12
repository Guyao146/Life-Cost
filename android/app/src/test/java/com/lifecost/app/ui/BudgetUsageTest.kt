package com.lifecost.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetUsageTest {
    @Test
    fun centsDetermineBudgetWarningAndExcess() {
        assertFalse(BudgetUsage(100, 79).warning)
        assertTrue(BudgetUsage(100, 80).warning)
        assertEquals("即将用完 · 还可支出 ¥0.20", BudgetUsage(100, 80).message)
        assertEquals("预算已用完", BudgetUsage(100, 100).message)
        assertEquals("已超支 ¥0.01", BudgetUsage(100, 101).message)
        assertEquals(1f, BudgetUsage(100, 101).fraction, 0f)
    }

    @Test
    fun initialBalanceAllowsZeroAndDebtButRejectsSubCents() {
        assertEquals(0.0, parseBalance("0.00"))
        assertEquals(-15.03, parseBalance("-15.03"))
        assertEquals(0.01, parseBalance("0.01"))
        listOf("0.0001", "-0.003", "-1e4", "Infinity", "NaN", "").forEach { assertNull(parseBalance(it)) }
    }
}
