package com.vick.toycamera.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.vick.toycamera.CameraViewModel
import com.vick.toycamera.Problem
import com.vick.toycamera.R
import com.vick.toycamera.Shot
import com.vick.toycamera.Work

/** A photo that was just taken and is not in the gallery yet. */
@Composable
fun NewShotScreen(model: CameraViewModel, shot: Shot) {
    var asking by remember(shot) { mutableStateOf(false) }
    val idle = model.work == Work.Idle
    val chosen = model.choosing != null
    BackHandler { if (idle) { if (chosen) model.chooseAnother() else asking = true } }
    val message = when {
        model.work == Work.Saving -> stringResource(R.string.saving)
        model.problem == Problem.Save -> stringResource(R.string.save_failed)
        else -> null
    }
    Review(shot, message) {
        if (chosen) TextButton(model::chooseAnother, enabled = idle) { Text(stringResource(R.string.choose_another)) }
        Row(Modifier.fillMaxWidth().padding(24.dp, 8.dp, 24.dp, 20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            OutlinedButton(model::discardPending, Modifier.weight(1f), enabled = idle) { Text(stringResource(R.string.discard)) }
            Button(model::savePending, Modifier.weight(1f), enabled = idle) { Text(stringResource(R.string.save)) }
        }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(R.string.save_question)) },
            confirmButton = { TextButton({ asking = false; model.savePending() }) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton({ asking = false; model.discardPending() }) { Text(stringResource(R.string.discard)) } },
        )
    }
}

/** A photo that is already in the gallery: only for looking at. */
@Composable
fun SavedShotScreen(shot: Shot, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    Review(shot, null) {}
}

@Composable
private fun Review(shot: Shot, message: String?, actions: @Composable ColumnScope.() -> Unit) {
    var showNormal by remember(shot) { mutableStateOf(false) }
    var zoom by remember(shot) { mutableStateOf(ZoomState()) }
    Column(
        Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.weight(1f).fillMaxWidth().clipToBounds().pointerInput(shot) {
                detectReviewGestures(onCompare = { showNormal = it }) { centroid, pan, factor ->
                    val view = size.toSize()
                    val fitted = ZoomState.fit(shot.merged.width, shot.merged.height, view)
                    zoom = zoom.transform(centroid - Offset(view.width / 2, view.height / 2), pan, factor, view, fitted)
                }
            },
        ) {
            val label = stringResource(if (!showNormal) R.string.label_merged else if (shot.stacked) R.string.label_single else R.string.label_normal)
            val image = remember(shot, showNormal) { (if (showNormal) shot.normal else shot.merged).asImageBitmap() }
            Image(
                image, label,
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = zoom.scale
                    scaleY = zoom.scale
                    translationX = zoom.offset.x
                    translationY = zoom.offset.y
                },
                contentScale = ContentScale.Fit,
            )
            Text(
                label, color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(12.dp).background(Color(0x99000000), CircleShape).padding(14.dp, 6.dp),
            )
        }
        val warning = message ?: when {
            shot.single -> stringResource(R.string.warn_single)
            shot.dropped > 0 -> stringResource(R.string.warn_dropped, shot.dropped)
            shot.focusDropped > 0 -> stringResource(R.string.warn_focus)
            else -> null
        }
        Text(
            warning ?: stringResource(if (shot.stacked) R.string.hold_compare_single else R.string.hold_compare),
            color = if (warning != null) MaterialTheme.colorScheme.primary else Color.LightGray,
            textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
        )
        actions()
    }
}

/** Short enough to feel instant, long enough that a pinch or drag does not flash the other picture. */
private const val HOLD_MS = 200L

/** One finger held still compares; moving it pans, and two fingers zoom. */
private suspend fun PointerInputScope.detectReviewGestures(
    onCompare: (Boolean) -> Unit,
    onTransform: (centroid: Offset, pan: Offset, zoom: Float) -> Unit,
) = awaitEachGesture {
    val down = awaitFirstDown()
    // True: moving. False: lifted. Null: held still.
    val moving = withTimeoutOrNull(HOLD_MS) {
        var result: Boolean? = null
        while (result == null) {
            val pressed = awaitPointerEvent().changes.filter { it.pressed }
            result = when {
                pressed.isEmpty() -> false
                pressed.size > 1 || (pressed[0].position - down.position).getDistance() > viewConfiguration.touchSlop -> true
                else -> null
            }
        }
        result
    }
    if (moving == false) return@awaitEachGesture
    if (moving == null) {
        onCompare(true)
        try {
            // Until the finger lifts or a second one starts a pinch.
            do { val event = awaitPointerEvent() } while (event.changes.count { it.pressed } == 1)
        } finally {
            onCompare(false)
        }
    }
    while (currentEvent.changes.any { it.pressed }) {
        val event = awaitPointerEvent()
        val centroid = event.calculateCentroid()
        if (centroid != Offset.Unspecified) onTransform(centroid, event.calculatePan(), event.calculateZoom())
        event.changes.forEach { it.consume() }
    }
}
