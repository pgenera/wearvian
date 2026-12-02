package org.fivesevenfive.wearvian.comms

import org.junit.Assert.assertEquals
import org.junit.Test

class CompanionStatusTest {

    @Test
    fun capableNodeMeansInstalled() {
        assertEquals(CompanionStatus.INSTALLED, CompanionStatus.classify(connectedNodes = 1, capableNodes = 1))
        // Phone momentarily out of reach but the companion is known: still installed.
        assertEquals(CompanionStatus.INSTALLED, CompanionStatus.classify(connectedNodes = 0, capableNodes = 1))
    }

    @Test
    fun connectedPhoneWithoutCapabilityMeansNotInstalled() {
        assertEquals(CompanionStatus.NOT_INSTALLED, CompanionStatus.classify(connectedNodes = 1, capableNodes = 0))
    }

    @Test
    fun noPhoneConnectedCantTell() {
        assertEquals(CompanionStatus.NO_PHONE, CompanionStatus.classify(connectedNodes = 0, capableNodes = 0))
    }
}
