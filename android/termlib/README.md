# Terminal library and GL renderer

`:termlib` owns the integrated terminal library, native builds, Android IME
bridge, and GL renderer. It is a leaf in the Gradle project graph. It builds the
pinned upstream source with the local patch queue and uses AndroidX, Compose,
and Kotlin coroutines.

The renderer's CPU-side, scene, and rendering tests (`TerminalGlCoreTest`,
`TerminalGlSceneTest`, and `TerminalRenderingTest`) live in this module, whose
host tests find the JNI library it builds for your computer (`hostJniLibrary`).
The engine's rendering tests (`TerminalEngineRenderingTest`) live in `:app`, and
program replay (`ProgramReplayTest`) lives in `:programs`. These tests read
termlib's state through its test fixtures (`TerminalTestAccess`).
[Rendering](../../docs/rendering.md#testing) lists the test classes and the
command that runs them.
