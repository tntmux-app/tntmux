package com.tntmux.core.input

/** Groups shown in the extra-keys editor. */
enum class ExtraKeyGroup {
    MODIFIERS,
    KEYS,
    NAVIGATION,
    FUNCTION,
    SYMBOLS,
    ACTIONS,
    MACROS,
}

/** One key of the configurable row. [id] is persisted and never changes once shipped. */
sealed interface ExtraKeyItem {
    val id: String
    val label: String
    val group: ExtraKeyGroup
}

/** Ctrl, Alt and Shift: a tap applies to the next key, a long press locks. */
enum class TerminalModifier(
    override val id: String,
    override val label: String,
    val mask: Int,
) : ExtraKeyItem {
    CTRL("ctrl", "Ctrl", 4),
    ALT("alt", "Alt", 2),
    SHIFT("shift", "Shift", 1);

    override val group: ExtraKeyGroup
        get() = ExtraKeyGroup.MODIFIERS
}

enum class LatchState {
    OFF,
    NEXT_KEY,
    LOCKED,
}

/**
 * Modifier latches as libvterm masks (Shift=1, Alt=2, Ctrl=4): the low three bits apply to the next
 * key only, the next three stay until unlocked.
 */
@JvmInline
value class ModifierLatch(val bits: Int = 0) {
    /** Active modifiers for the next key. */
    val mask: Int
        get() = (bits or (bits shr 3)) and 7

    fun active(modifier: TerminalModifier): Boolean = mask and modifier.mask != 0

    fun state(modifier: TerminalModifier): LatchState =
        when {
            bits and (modifier.mask shl 3) != 0 -> LatchState.LOCKED
            bits and modifier.mask != 0 -> LatchState.NEXT_KEY
            else -> LatchState.OFF
        }

    /** A tap arms or clears; a lock request toggles the lock. */
    fun toggled(modifier: TerminalModifier, lock: Boolean): ModifierLatch {
        val cleared = ModifierLatch(bits and (modifier.mask or (modifier.mask shl 3)).inv())
        return when {
            lock && state(modifier) != LatchState.LOCKED ->
                ModifierLatch(cleared.bits or (modifier.mask shl 3))
            state(modifier) != LatchState.OFF -> cleared
            else -> ModifierLatch(bits or modifier.mask)
        }
    }

    /** After a key: one-shot modifiers are spent, locked ones remain. */
    fun withoutOneShot(): ModifierLatch = ModifierLatch(bits and 7.inv())
}

const val MAX_EXTRA_KEYS = 128
const val DEFAULT_EXTRA_KEY_ROWS = 2

private val EXTRA_KEY_ID = Regex("[a-z][a-z0-9_]{0,23}")

/** Every key the row can show, and the persisted row's resolution. */
object ExtraKeyCatalog {
    val all: List<ExtraKeyItem> =
        TerminalModifier.entries + ExtraKey.entries + BindingAction.entries

    /** Termux's familiar two rows: Esc / - Home ↑ End PgUp, then Tab Ctrl Alt ← ↓ → PgDn. */
    private val DEFAULT_IDS =
        listOf(
            "esc",
            "slash",
            "minus",
            "home",
            "up",
            "end",
            "pgup",
            "tab",
            "ctrl",
            "alt",
            "left",
            "down",
            "right",
            "pgdn",
        )

    private val byId = all.associateBy { it.id }

    /**
     * Null means the defaults; unknown (newer) and duplicate ids are skipped, never fatal. A
     * macro's id is its key.
     */
    fun resolve(ids: List<String>?, macros: List<SavedMacro>): List<ExtraKeyItem> {
        val macroKeys = macros.associate { it.id to MacroKey(it) }
        return (ids ?: DEFAULT_IDS).distinct().mapNotNull { byId[it] ?: macroKeys[it] }
    }

    /** The defaults are stored as null so they can improve later. */
    fun idsFor(keys: List<ExtraKeyItem>): List<String>? =
        keys.map { it.id }.takeUnless { it == DEFAULT_IDS }

    fun isValidId(id: String): Boolean = EXTRA_KEY_ID.matches(id)
}

/** Split in order; the first rows take the extra key when it does not divide evenly. */
fun <T> List<T>.rowsOf(rows: Int): List<List<T>> =
    if (isEmpty()) listOf(emptyList()) else chunked((size + rows - 1) / rows)

/** Editor draft: add at the end or remove. */
fun List<ExtraKeyItem>.toggled(item: ExtraKeyItem): List<ExtraKeyItem> =
    if (item in this) this - item else this + item

/** Editor draft: move one key, clamped to the row. */
fun List<ExtraKeyItem>.moved(index: Int, delta: Int): List<ExtraKeyItem> =
    toMutableList().apply { add((index + delta).coerceIn(0, lastIndex), removeAt(index)) }
