package app.tapir.agent.ui.chat

import kotlin.test.Test
import kotlin.test.assertEquals

class ChoiceGridTest {

    @Test
    fun fourButtonsInOneRowWhenTheyFit() {
        // Landscape panel: 1400 px, four labels up to 300 px, 24 px gaps: cells of 332 px.
        assertEquals(4, ChoiceGrid.columns(4, 1400, listOf(300, 280, 260, 200), 24))
        assertEquals(listOf(4), ChoiceGrid.rows(4, 4))
    }

    @Test
    fun otherwiseTwoRowsOfTwo() {
        // Portrait: 1000 px; one row would give 232 px cells, too small for a 300 px label.
        assertEquals(2, ChoiceGrid.columns(4, 1000, listOf(300, 280, 260, 200), 24))
        assertEquals(listOf(2, 2), ChoiceGrid.rows(4, 2))
    }

    @Test
    fun oneToARowWhenEvenTwoDoNotFit() {
        assertEquals(1, ChoiceGrid.columns(4, 500, listOf(300, 280, 260, 200), 24))
        assertEquals(listOf(1, 1, 1, 1), ChoiceGrid.rows(4, 1))
    }

    @Test
    fun fewerButtonsKeepTheirRowAndAnOddLastRowIsShort() {
        assertEquals(2, ChoiceGrid.columns(2, 1000, listOf(300, 300), 24))
        assertEquals(1, ChoiceGrid.columns(1, 1000, listOf(300), 24))
        assertEquals(2, ChoiceGrid.columns(3, 800, listOf(300, 300, 300), 24))
        assertEquals(listOf(2, 1), ChoiceGrid.rows(3, 2))
    }
}
