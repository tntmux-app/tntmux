package com.tntmux.programs

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class ProgramReplayTest {
    // Checks the program plugins against recordings of their real programs ([ProgramReplay]).
    @Test
    fun eachProgramRecordingReadsAsTypedThroughItsPlugin() = ProgramReplay.checkEachRecording()
}
