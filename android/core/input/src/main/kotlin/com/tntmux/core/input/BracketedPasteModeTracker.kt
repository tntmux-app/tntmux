package com.tntmux.core.input

/**
 * Shared bounded streaming recognition of a program's paste and mouse modes.
 *
 * This deliberately does not emulate a screen. It follows ECMA-48 control boundaries closely enough
 * that a `?2004h` lookalike inside text or a control string cannot change policy, and it retains
 * only integer/parser state across arbitrarily fragmented terminal output.
 */
class BracketedPasteModeTracker(
    initialMouse: TerminalMouseMode = TerminalMouseMode(),
    initialBracketedPaste: Boolean = true,
) {
    var mouseMode: TerminalMouseMode = initialMouse
        private set

    var mouseRevision = 0L
        private set

    private fun updateMouse(value: TerminalMouseMode) {
        if (mouseMode != value) {
            mouseMode = value
            mouseRevision++
        }
    }

    private fun resetModes() {
        useBracketedPaste = false
        updateMouse(TerminalMouseMode())
    }

    private enum class State {
        GROUND,
        ESCAPE,
        CSI_LEADER,
        CSI_ARGUMENTS,
        CSI_INTERMEDIATE,
        OSC_STRING,
        DCS_COMMAND,
        CONTROL_STRING,
        OSC_STRING_ESCAPE,
        DCS_COMMAND_ESCAPE,
        CONTROL_STRING_ESCAPE,
    }

    /**
     * Whether to bracket a paste (DEC mode 2004). Starts from tmux's `#{bracket_paste_flag}` when
     * reported (tmux 3.7+), defaulting to enabled on older tmux until the program resets the mode.
     */
    var useBracketedPaste = initialBracketedPaste
        private set

    private var state = State.GROUND
    private var escapeHasIntermediate = false
    private var csiLeaderLength = 0
    private var csiLeaderIsPrivate = false
    private var csiParameterHasDigits = false
    private var csiParameter = 0
    private var csiContains2004 = false
    private var csiMouseTracking = 0
    private var csiMouseReset = false
    private var csiMouseSgr = false
    private var csiMouseUtf8 = false
    private var csiIntermediateLength = 0
    private var csiIntermediateBang = false

    fun accept(bytes: ByteArray) {
        bytes.forEach { accept(it.toInt() and 0xff) }
    }

    private fun accept(value: Int) {
        if (value == NUL || value == DEL) return
        if (value == CAN || value == SUB) {
            state = State.GROUND
            return
        }
        when (state) {
            State.GROUND -> acceptGround(value)
            State.ESCAPE -> acceptEscape(value)
            State.CSI_LEADER -> acceptCsiLeader(value)
            State.CSI_ARGUMENTS -> acceptCsiArguments(value)
            State.CSI_INTERMEDIATE -> acceptCsiIntermediate(value)
            State.OSC_STRING -> acceptOscString(value)
            State.DCS_COMMAND -> acceptDcsCommand(value)
            State.CONTROL_STRING -> acceptControlString(value)
            State.OSC_STRING_ESCAPE,
            State.CONTROL_STRING_ESCAPE -> acceptStringEscape(value)
            State.DCS_COMMAND_ESCAPE -> acceptDcsCommandEscape(value)
        }
    }

    private fun acceptGround(value: Int) {
        when (value) {
            ESC -> startEscape()
        // Terminal.cpp fixes libvterm in UTF-8 mode. Its parser disables
        // every raw C1 control in that mode, so all high bytes are text.
        }
    }

    private fun acceptEscape(value: Int) {
        when (value) {
            ESC -> startEscape()
            in 0x00..0x1f -> Unit
            in 0x20..0x2f -> escapeHasIntermediate = true
            '['.code -> if (escapeHasIntermediate) state = State.GROUND else startCsi()
            ']'.code -> state = if (escapeHasIntermediate) State.GROUND else State.OSC_STRING
            'P'.code -> state = if (escapeHasIntermediate) State.GROUND else State.DCS_COMMAND
            'X'.code,
            '^'.code,
            '_'.code -> state = if (escapeHasIntermediate) State.GROUND else State.CONTROL_STRING
            'c'.code ->
                if (!escapeHasIntermediate) {
                    resetModes()
                    state = State.GROUND
                } else state = State.GROUND
            else ->
                if (value in 0x30..0x7e || value == CAN || value == SUB) {
                    state = State.GROUND
                }
        }
    }

    private fun startEscape() {
        state = State.ESCAPE
        escapeHasIntermediate = false
    }

    private fun startCsi() {
        state = State.CSI_LEADER
        csiLeaderLength = 0
        csiLeaderIsPrivate = false
        csiParameterHasDigits = false
        csiParameter = 0
        csiContains2004 = false
        csiMouseTracking = 0
        csiMouseReset = false
        csiMouseSgr = false
        csiMouseUtf8 = false
        csiIntermediateLength = 0
        csiIntermediateBang = false
    }

    private fun acceptCsiLeader(value: Int) {
        when {
            value == ESC -> startEscape()
            value in 0x00..0x1f -> Unit
            value >= 0x80 -> {
                // Libvterm rejects a high byte in CSI and returns to normal;
                // it does not reprocess that byte as a control.
                state = State.GROUND
            }
            value in 0x3c..0x3f -> {
                csiLeaderIsPrivate = csiLeaderLength == 0 && value == '?'.code
                csiLeaderLength = (csiLeaderLength + 1).coerceAtMost(2)
            }
            else -> {
                state = State.CSI_ARGUMENTS
                acceptCsiArguments(value)
            }
        }
    }

    private fun acceptCsiArguments(value: Int) {
        when {
            value == ESC -> startEscape()
            value in 0x00..0x1f -> Unit
            value >= 0x80 -> state = State.GROUND
            value in '0'.code..'9'.code -> {
                csiParameterHasDigits = true
                val digit = value - '0'.code
                // CSI_ARG() exposes only the low 31 bits of libvterm's parsed
                // long. Accumulate that effective value directly: state stays
                // bounded for arbitrarily many digits and decimal values such
                // as 2147485652 correctly alias DEC mode 2004.
                csiParameter = ((csiParameter.toLong() * 10L + digit) and CSI_ARGUMENT_MASK).toInt()
            }
            value == ';'.code || value == ':'.code -> commitCsiParameter()
            else -> {
                commitCsiParameter()
                state = State.CSI_INTERMEDIATE
                acceptCsiIntermediate(value)
            }
        }
    }

    private fun acceptCsiIntermediate(value: Int) {
        when {
            value == ESC -> startEscape()
            value in 0x00..0x1f -> Unit
            value >= 0x80 -> state = State.GROUND
            value in 0x20..0x2f -> {
                csiIntermediateBang = csiIntermediateLength == 0 && value == '!'.code
                csiIntermediateLength = (csiIntermediateLength + 1).coerceAtMost(2)
            }
            value in 0x40..0x7e -> finishCsi(value)
            // Argument or leader syntax after the intermediate phase is an
            // invalid CSI in libvterm and cancels the sequence immediately.
            else -> state = State.GROUND
        }
    }

    private fun commitCsiParameter() {
        if (csiParameterHasDigits)
            when (csiParameter) {
                1000,
                1002,
                1003 -> {
                    csiMouseTracking = csiParameter
                    csiMouseReset = true
                }
                1001 -> csiMouseReset = true // Set is ignored; reset clears tracking in tmux.
                1005 -> csiMouseUtf8 = true
                1006 -> csiMouseSgr = true
            }
        if (csiParameterHasDigits && csiParameter == BRACKETED_PASTE_MODE) {
            csiContains2004 = true
        }
        csiParameterHasDigits = false
        csiParameter = 0
    }

    private fun finishCsi(finalByte: Int) {
        if (csiLeaderLength == 1 && csiLeaderIsPrivate && csiIntermediateLength == 0) {
            if (csiContains2004)
                when (finalByte) {
                    'h'.code -> useBracketedPaste = true
                    'l'.code -> useBracketedPaste = false
                }
            if (finalByte == 'h'.code || finalByte == 'l'.code) {
                val enabled = finalByte == 'h'.code
                val tracking =
                    when {
                        !enabled && csiMouseReset -> TerminalMouseTracking.OFF
                        csiMouseTracking == 0 -> mouseMode.tracking
                        csiMouseTracking == 1000 -> TerminalMouseTracking.PRESS
                        csiMouseTracking == 1002 -> TerminalMouseTracking.DRAG
                        else -> TerminalMouseTracking.MOTION
                    }
                updateMouse(
                    TerminalMouseMode(
                        tracking,
                        if (csiMouseSgr) enabled else mouseMode.sgr,
                        if (csiMouseUtf8) enabled else mouseMode.utf8,
                    ),
                )
            }
        } else if (
            csiLeaderLength == 0 &&
                csiIntermediateLength == 1 &&
                csiIntermediateBang &&
                finalByte == 'p'.code
        ) {
            // tmux ignores DECSTR; retain its mouse state. Preserve the
            // pre-existing conservative native/paste soft-reset policy.
            useBracketedPaste = false
        }
        state = State.GROUND
    }

    private fun acceptOscString(value: Int) {
        when (value) {
            BEL -> state = State.GROUND
            ESC -> state = State.OSC_STRING_ESCAPE
        }
    }

    private fun acceptControlString(value: Int) {
        when (value) {
            BEL -> state = State.GROUND
            ESC -> state = State.CONTROL_STRING_ESCAPE
        }
    }

    private fun acceptDcsCommand(value: Int) {
        when (value) {
            ESC -> state = State.DCS_COMMAND_ESCAPE
            in 0x40..0x7e -> state = State.CONTROL_STRING
        }
    }

    private fun acceptDcsCommandEscape(value: Int) {
        when (value) {
            // Before a DCS command final, libvterm hoists ESC \\ to a raw ST
            // byte and retains it as command data rather than terminating.
            '\\'.code -> state = State.DCS_COMMAND
            ESC -> Unit
            BEL -> {
                state = State.ESCAPE
                escapeHasIntermediate = false
            }
            in 0x00..0x1f -> Unit
            in 0x20..0x2f -> {
                state = State.ESCAPE
                escapeHasIntermediate = true
            }
            'c'.code -> {
                resetModes()
                state = State.GROUND
            }
            in 0x30..0x7e -> state = State.GROUND
            else -> {
                state = State.ESCAPE
                escapeHasIntermediate = false
            }
        }
    }

    private fun acceptStringEscape(value: Int) {
        when (value) {
            '\\'.code -> state = State.GROUND
            ESC -> Unit
            BEL -> {
                // BEL cancels the string, but it is not an ESC final. The
                // vendored parser therefore returns to normal with its prior
                // ESC still pending; a following '[' starts a real CSI.
                state = State.ESCAPE
                escapeHasIntermediate = false
            }
            in 0x00..0x1f -> Unit
            in 0x20..0x2f -> {
                // A non-ST ESC cancels the string. Preserve an actual escape
                // intermediate so its eventual final is consumed as escape,
                // never reinterpreted as a fresh CSI introducer.
                state = State.ESCAPE
                escapeHasIntermediate = true
            }
            'c'.code -> {
                // The cancelling byte is still parsed as the ESC final.
                resetModes()
                state = State.GROUND
            }
            in 0x30..0x7e -> state = State.GROUND
            else -> {
                // A high byte after ESC cancels the string, then remains an
                // unhandled byte of the still-pending escape in libvterm.
                state = State.ESCAPE
                escapeHasIntermediate = false
            }
        }
    }

    private companion object {
        const val BRACKETED_PASTE_MODE = 2004
        const val CSI_ARGUMENT_MASK = 0x7fff_ffffL
        const val BEL = 0x07
        const val NUL = 0x00
        const val CAN = 0x18
        const val SUB = 0x1a
        const val ESC = 0x1b
        const val DEL = 0x7f
    }
}
