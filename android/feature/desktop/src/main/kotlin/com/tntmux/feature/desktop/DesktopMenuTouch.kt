package com.tntmux.feature.desktop

import android.view.ViewConfiguration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Handles the hold and tap that open the drawer on the empty desktop. */
internal class DesktopMenuTouch(
    private val targetView: DesktopMenuTargetView,
    private val holder: DesktopStateHolder,
    private val popups: DesktopPopups,
    private val scope: () -> CoroutineScope,
    private val haptic: () -> Unit,
    private val consumeTouch: () -> Unit,
) {
    private var timeout: Job? = null
    private var hold: Job? = null

    fun down(x: Float, y: Float, finger: Boolean, background: Boolean, focused: Boolean) {
        val blank = finger && background
        if (holder.menuTarget.down(x, y, blank && !focused)) hide(false)
        cancelHold()
        if (blank || (finger && holder.menuTarget.at != null)) {
            hold =
                scope().launch {
                    delay(ViewConfiguration.getLongPressTimeout().toLong())
                    hold = null
                    if (popups.over) return@launch
                    haptic()
                    if (holder.menuTarget.other()) hide(true)
                    consumeTouch()
                    popups.drawer.open = true
                }
        }
    }

    fun observe(step: DesktopTouchStep, pointers: Int) {
        val captured = step.decision.captureStarted || pointers > 1
        if (captured || step.ended) cancelHold()
        if (captured || (step.ended && !step.tap)) dismiss()
    }

    /** Returns true when tapping the target opened the drawer and consumed the tap. */
    fun finish(step: DesktopTouchStep, desktop: PixelRect): Boolean {
        if (!step.tap) return false
        when (holder.menuTarget.tapped()) {
            MenuTargetTap.OPEN -> {
                hide(true)
                popups.drawer.open = true
                return true
            }
            MenuTargetTap.SHOW ->
                if (step.completed) {
                    val (x, y) = holder.menuTarget.at!!
                    targetView.show(x, y)
                    holder.menuTargetShown(desktop)
                    timeout =
                        scope().launch {
                            delay(5_000)
                            holder.menuTarget.dismiss()
                            hide(false)
                        }
                }
            MenuTargetTap.NONE -> Unit
        }
        return false
    }

    fun update(place: PixelRect?) {
        if (holder.menuTargetLeft(place)) hide(false)
    }

    fun cancelHold() {
        hold?.cancel()
        hold = null
    }

    fun dismiss() {
        if (holder.menuTarget.other()) hide(false)
    }

    fun clear() {
        cancelHold()
        holder.menuTarget.dismiss()
        hide(false)
        targetView.clear()
    }

    private fun hide(opens: Boolean) {
        timeout?.cancel()
        timeout = null
        holder.menuTargetHidden()
        targetView.hide(opens)
    }
}
