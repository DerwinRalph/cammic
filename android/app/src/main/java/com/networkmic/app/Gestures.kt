package com.networkmic.app

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Calls [action] on a double tap, without taking the taps away from what is underneath
 * (a slider still moves as usual): used to put a slider back to its usual value.
 */
fun Modifier.onDoubleTap(action: () -> Unit): Modifier = pointerInput(Unit) {
    var lastTap = 0L
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val up = waitForUpOrCancellation(pass = PointerEventPass.Initial) ?: return@awaitEachGesture
        val quick = up.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis
        if (quick && lastTap != 0L && down.uptimeMillis - lastTap < viewConfiguration.doubleTapTimeoutMillis) {
            lastTap = 0L
            action()
        } else {
            lastTap = if (quick) up.uptimeMillis else 0L
        }
    }
}
