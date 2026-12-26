package com.vick.toycamera.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.vick.toycamera.CameraViewModel
import com.vick.toycamera.Choice
import com.vick.toycamera.Problem
import com.vick.toycamera.R
import com.vick.toycamera.Work
import kotlinx.coroutines.launch

/** Several photos from one press, to keep the one in which nobody blinks. */
@Composable
fun ChooseScreen(model: CameraViewModel, choice: Choice) {
    val idle = model.work == Work.Idle
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState(choice.current) { choice.takes.size }
    val images = remember(choice) { choice.takes.map { it.preview.asImageBitmap() } }
    // Shared, so that the same face stays in view from one photo to the next.
    var zoom by remember(choice) { mutableStateOf(ZoomState()) }
    var asking by remember(choice) { mutableStateOf(false) }
    BackHandler { if (idle) asking = true }
    Column(
        Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.weight(1f).fillMaxWidth().clipToBounds().pointerInput(choice) {
                awaitEachGesture {
                    // Sees each touch before the pager does, and leaves it only plain swipes.
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val centroid = event.calculateCentroid()
                        if (centroid != Offset.Unspecified && (zoom.scale > 1f || event.changes.count { it.pressed } > 1)) {
                            val view = size.toSize()
                            val photo = images[pager.currentPage]
                            zoom = zoom.transform(
                                centroid - Offset(view.width / 2, view.height / 2), event.calculatePan(), event.calculateZoom(),
                                view, ZoomState.fit(photo.width, photo.height, view),
                            )
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        ) {
            HorizontalPager(pager, Modifier.fillMaxSize()) { n ->
                Box(Modifier.fillMaxSize().clipToBounds()) {
                    Image(
                        images[n], stringResource(R.string.photo_number, n + 1, images.size),
                        Modifier.fillMaxSize().graphicsLayer {
                            scaleX = zoom.scale
                            scaleY = zoom.scale
                            translationX = zoom.offset.x
                            translationY = zoom.offset.y
                        },
                        contentScale = ContentScale.Fit,
                    )
                    Text(
                        note(choice, n) ?: stringResource(R.string.photo_number, n + 1, images.size), color = Color.White,
                        modifier = Modifier.align(Alignment.TopCenter).padding(12.dp).background(Color(0x99000000), CircleShape).padding(14.dp, 6.dp),
                    )
                }
            }
        }
        val work = model.work
        val message = when {
            work is Work.Merging -> stringResource(R.string.merging, work.percent)
            work == Work.Saving -> stringResource(R.string.saving)
            model.problem == Problem.Save -> stringResource(R.string.save_failed)
            choice.verdict.closed.size == images.size -> stringResource(R.string.all_closed)
            else -> null
        }
        Text(
            message ?: stringResource(R.string.choose_hint),
            color = if (message != null) MaterialTheme.colorScheme.primary else Color.LightGray,
            textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for ((n, image) in images.withIndex()) {
                val selected = pager.currentPage == n
                val shape = RoundedCornerShape(8.dp)
                Column(
                    Modifier.selectable(selected, idle, Role.RadioButton) { scope.launch { pager.animateScrollToPage(n) } },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Image(
                        image, stringResource(R.string.photo_number, n + 1, images.size),
                        Modifier.size(72.dp).clip(shape)
                            .border(3.dp, if (selected) MaterialTheme.colorScheme.primary else Color.Transparent, shape),
                        contentScale = ContentScale.Crop,
                    )
                    // Never empty, so that all the thumbnails line up.
                    Text(note(choice, n) ?: " ", color = Color.LightGray, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(24.dp, 8.dp, 24.dp, 20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            OutlinedButton({ asking = true }, Modifier.weight(1f), enabled = idle) { Text(stringResource(R.string.discard)) }
            Button({ model.useTake(pager.currentPage) }, Modifier.weight(1f), enabled = idle) {
                Text(stringResource(if (choice.direct) R.string.save else R.string.use_this))
            }
        }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(R.string.discard_question)) },
            confirmButton = { TextButton({ asking = false; model.discardPending() }) { Text(stringResource(R.string.discard)) } },
            dismissButton = { TextButton({ asking = false }) { Text(stringResource(R.string.keep_choosing)) } },
        )
    }
}

/** What the eye check found out about photo [n], if anything. */
@Composable
private fun note(choice: Choice, n: Int): String? = when {
    n in choice.verdict.closed -> stringResource(R.string.eyes_closed)
    choice.verdict.suggested && n == choice.verdict.best -> stringResource(R.string.suggested)
    else -> null
}
