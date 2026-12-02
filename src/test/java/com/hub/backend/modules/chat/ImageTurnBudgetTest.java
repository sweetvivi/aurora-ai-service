package com.hub.backend.modules.chat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ImageTurnBudgetTest {

    @Test
    void singleCallTakesEntireBudget() {
        ImageTurnBudget budget = new ImageTurnBudget(4);
        assertArrayEquals(new int[] {4}, budget.allocate(1));
        assertEquals(0, budget.remaining());
        assertArrayEquals(new int[] {0}, budget.allocate(1));
    }

    @Test
    void fourStyleCallsSplitFourBudget() {
        ImageTurnBudget budget = new ImageTurnBudget(4);
        assertArrayEquals(new int[] {1, 1, 1, 1}, budget.allocate(4));
        assertEquals(0, budget.remaining());
    }

    @Test
    void twoCallsSplitEvenly() {
        ImageTurnBudget budget = new ImageTurnBudget(4);
        assertArrayEquals(new int[] {2, 2}, budget.allocate(2));
        assertEquals(0, budget.remaining());
    }

    @Test
    void moreCallsThanBudgetGivesOnesThenZeros() {
        ImageTurnBudget budget = new ImageTurnBudget(2);
        assertArrayEquals(new int[] {1, 1, 0, 0}, budget.allocate(4));
        assertEquals(0, budget.remaining());
    }

    @Test
    void secondBatchSeesExhaustedBudget() {
        ImageTurnBudget budget = new ImageTurnBudget(4);
        assertArrayEquals(new int[] {4}, budget.allocate(1));
        assertArrayEquals(new int[] {0, 0}, budget.allocate(2));
    }

    @Test
    void unevenSplitPutsRemainderOnLeadingCalls() {
        ImageTurnBudget budget = new ImageTurnBudget(5);
        // 对话模块通常封顶 4，这里只验证均分余数挂在前几项
        assertArrayEquals(new int[] {2, 2, 1}, budget.allocate(3));
    }
}
