package ro.cobrabm.fexdroid

import org.junit.Assert.*
import org.junit.Test

class ProcessTreeTest {
    @Test fun parentAfterNameWithSpacesAndParentheses() {
        assertEquals(123, ProcessTree.parentPid("450 (worker ) (2)) S 123 0 0"))
        assertEquals(0, ProcessTree.parentPid("1 (init) R 0 1"))
        for (bad in listOf("", "450 (a)", "450 a S 1 2", "450 (a) S ? 0", "450 (a) S 1"))
            assertNull(ProcessTree.parentPid(bad))
    }

    @Test fun sharedSnapshotKeepsOrderAndAvoidsDuplicates() {
        val parents = mapOf(10 to 9, 11 to 10, 12 to 10, 13 to 11, 20 to 1, 21 to 20, 30 to 9)
        assertEquals(listOf(10, 11, 12, 13, 20, 21), ProcessTree.targets(listOf(10, 11, 10, 20), parents, 9))
    }

    @Test fun neverExpandAppOrInitAndTolerateCycles() {
        val parents = mapOf(12 to 1, 13 to 9, 30 to 31, 31 to 30)
        assertEquals(listOf(30, 31), ProcessTree.targets(listOf(-1, 0, 1, 9, 30), parents, 9))
    }

    @Test fun largeTreeUsesIterativeTraversal() {
        val parents = (3..10002).associateWith { it - 1 }
        assertEquals((2..10002).toList(), ProcessTree.targets(listOf(2, 5000), parents, 20000))
    }
}
