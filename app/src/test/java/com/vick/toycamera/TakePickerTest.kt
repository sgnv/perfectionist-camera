package com.vick.toycamera

import com.vick.toycamera.camera.Face
import com.vick.toycamera.camera.TakePicker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TakePickerTest {
    private val open = Face(0.95f, 0.9f)
    private val shut = Face(0.05f, 0.1f)
    private val unknown = Face(null, null)

    @Test
    fun aBlinkIsMarkedAndNotSuggested() {
        val v = TakePicker.pick(listOf(listOf(shut), listOf(Face(0.6f, 0.7f)), listOf(open)))
        assertEquals(setOf(0), v.closed)
        assertEquals(2, v.best)
        assertTrue(v.suggested)
    }

    @Test
    fun oneClosedEyeCounts() {
        assertEquals(setOf(1), TakePicker.pick(listOf(listOf(open), listOf(Face(0.9f, 0.1f)))).closed)
    }

    @Test
    fun ifEverybodyBlinksEveryTimeNothingIsSuggested() {
        val v = TakePicker.pick(listOf(listOf(shut), listOf(Face(0.2f, 0.3f)), listOf(shut)))
        assertEquals(setOf(0, 1, 2), v.closed)
        assertEquals(1, v.best)
        assertFalse(v.suggested)
    }

    @Test
    fun inAGroupTheFewestBlinksWin() {
        val v = TakePicker.pick(listOf(listOf(shut, shut, open), listOf(open, shut, open), listOf(shut, shut, shut)))
        assertEquals(1, v.best)
        assertFalse(v.suggested)
    }

    @Test
    fun aMissingFaceIsWorseThanAnOpenOne() {
        val v = TakePicker.pick(listOf(listOf(open), emptyList(), listOf(open, Face(0.7f, 0.7f))))
        assertEquals(2, v.best)
        assertTrue(v.closed.isEmpty())
    }

    @Test
    fun withoutFacesTheFirstIsShownAndNothingIsClaimed() {
        for (faces in listOf(emptyList(), listOf(unknown))) {
            val v = TakePicker.pick(List(3) { faces })
            assertEquals(0, v.best)
            assertTrue(v.closed.isEmpty())
            assertFalse(v.suggested)
        }
    }
}
