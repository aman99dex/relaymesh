package io.github.aman99dex.relaymesh.sim

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SimulationTest {
    @Test fun `same seed gives the same run`() {
        val (a, b) = List(2) { static(FULL, 50, 6.0, loss = 0.1, seeds = 1).first }
        assertEquals(a.latenciesMs, b.latenciesMs)
        assertEquals(a.bytes, b.bytes)
    }

    @Test fun `naive flooding on a perfect static network delivers exactly what is reachable`() {
        val (r, possible) = static(NAIVE, 50, 6.0, seeds = 2)
        assertEquals(possible, r.delivery, 1e-9) // an independent check: the ceiling comes from a graph search
    }

    @Test fun `store-and-forward recovers what loss takes from naive flooding`() {
        val naive = static(NAIVE, 50, 6.0, loss = 0.2, seeds = 2).first
        val full = static(FULL, 50, 6.0, loss = 0.2, seeds = 2).first
        assertTrue(full.delivery > naive.delivery, "${full.delivery} vs ${naive.delivery}")
    }
}
