# Program plugins

The `:programs` Gradle module holds the program plugin registry, the rules that
recognize a pane's program, and each program's input and copy rules, which read
the screen through termlib's screen API. To add a plugin, follow
[Adding a plugin](../../docs/writing-program-plugins.md#adding-a-plugin).

From the repository root, run `scripts/dev/test.py ProgramsContractTest
ProgramReplayTest`.
