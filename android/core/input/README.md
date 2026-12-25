# Input model

`:core:input` owns the key catalog, input interpretation, paste tracking,
gestures, shortcuts, and macros. It is a leaf in the Gradle project graph. Its
serialized input records use kotlinx.serialization.

From the repository root, run `scripts/dev/test.py TerminalGestureTest`.
