package ro.cobrabm.fexdroid

import org.junit.Assert.*
import org.junit.Test

class RelativeMotionTest {
    private val events = mutableListOf<Pair<Int, Int>>()
    private val motion = RelativeMotion { x, y -> events.add(x to y) }

    @Test fun slowDiagonalMovementAccumulatesBothAxes() {
        repeat(40) { motion.move(0.25f, -0.5f) }
        assertEquals(20, events.size)
        assertEquals(10, events.sumOf { it.first })
        assertEquals(-20, events.sumOf { it.second })
        assertFalse((0 to 0) in events)
    }

    @Test fun reversingDirectionCancelsSubpixelRemainder() {
        motion.move(-0.75f, 0.25f)
        motion.move(0.75f, -0.25f)
        assertTrue(events.isEmpty())
        motion.move(3f, -5f)
        assertEquals(listOf(3 to -5), events)
    }

    @Test fun resetDropsRemainderAndInvalidSamplesDoNotPoisonInput() {
        motion.move(0.75f, -0.75f)
        motion.reset()
        motion.move(Float.NaN, Float.POSITIVE_INFINITY)
        motion.move(0.5f, -0.5f)
        assertTrue(events.isEmpty())
        motion.move(0.5f, -0.5f)
        assertEquals(listOf(1 to -1), events)
    }
}
