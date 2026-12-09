package org.example.project.ui.components

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Receives a notification whenever the person touches the screen. The till provides one that keeps a
 * step-up (manager approval) alive; the default does nothing.
 */
val LocalUserActivityReporter = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * Reports a press or a scroll to [LocalUserActivityReporter] without consuming it; a mouse merely moving
 * or hovering is not activity (it would keep a step-up alive on a till nobody is using). Observes on the
 * initial pass so a child that consumes the event still counts as activity. Put it on a root and on
 * each dialog body: a dialog is its own window and does not feed pointer events to the screen below.
 */
fun Modifier.reportUserActivity(): Modifier =
    composed {
        val report = LocalUserActivityReporter.current
        pointerInput(report) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press || event.type == PointerEventType.Scroll) report()
                }
            }
        }
    }
