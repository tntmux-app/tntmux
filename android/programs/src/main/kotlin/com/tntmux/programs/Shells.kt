package com.tntmux.programs

/*
 * The shells, recognized by their command. A script or pipeline that runs under a shell shows the shell's command, so
 * another program's box on the screen overrides a shell. A shell's input uses the generic reader: OSC 133 prompt marks
 * where the shell sends them (fish 4 sends them itself), and otherwise the prompt markers and the cursor's row.
 */

object Bash : ProgramPlugin {
    override val requiresInputRecording = false
    override val id = "bash"
    override val label = "bash"
    override val commands = setOf("bash")
    override val shell = true
}

object Zsh : ProgramPlugin {
    override val requiresInputRecording = false
    override val id = "zsh"
    override val label = "zsh"
    override val commands = setOf("zsh")
    override val shell = true
}

object Fish : ProgramPlugin {
    override val requiresInputRecording = false
    override val id = "fish"
    override val label = "fish"
    override val commands = setOf("fish")
    override val shell = true
}
