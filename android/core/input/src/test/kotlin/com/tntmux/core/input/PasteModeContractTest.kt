package com.tntmux.core.input

import org.junit.Test

class PasteModeContractTest {
    private fun subject(): PasteModeSubject {
        val tracker = BracketedPasteModeTracker()
        return PasteModeSubject(tracker::accept) { tracker.useBracketedPaste }
    }

    @Test fun explicitAndUnknownPastePolicies() = PasteModeContract.policy(::subject)

    @Test fun csiCancellationAndParameterOwnership() = PasteModeContract.csiBoundaries(::subject)

    @Test fun escapeIntermediateAndByteBoundaries() = PasteModeContract.escapeBoundaries(::subject)

    @Test fun controlStringEscapeBoundaries() = PasteModeContract.stringBoundaries(::subject)
}
