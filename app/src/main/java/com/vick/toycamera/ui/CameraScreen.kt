package com.vick.toycamera.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import com.vick.toycamera.CameraViewModel
import com.vick.toycamera.FocusNote
import com.vick.toycamera.FocusPoint
import com.vick.toycamera.Problem
import com.vick.toycamera.R
import com.vick.toycamera.Work
import com.vick.toycamera.camera.CameraStatus
import com.vick.toycamera.fusion.PhotoRatio
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
fun CameraScreen(model: CameraViewModel) {
    val context = LocalContext.current
    fun allowed() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(allowed()) }
    // Also covers granting it in system settings and coming back.
    LifecycleStartEffect(Unit) {
        granted = allowed()
        model.checkCard()
        onStopOrDispose { }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        if (granted) Camera(model) else Permission { granted = it }
    }
}

@Composable
private fun Permission(onResult: (Boolean) -> Unit) {
    val context = LocalContext.current
    var blocked by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        blocked = !ok && !ActivityCompat.shouldShowRequestPermissionRationale(context as Activity, Manifest.permission.CAMERA)
        onResult(ok)
    }
    Message(
        stringResource(R.string.permission_text),
        stringResource(if (blocked) R.string.permission_settings else R.string.permission_button),
    ) {
        if (blocked) {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
        } else {
            launcher.launch(Manifest.permission.CAMERA)
        }
    }
}

@Composable
private fun Message(text: String, action: String?, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
        if (action != null) Button(onClick) { Text(action) }
    }
}

@Composable
private fun Camera(model: CameraViewModel) {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees != ORIENTATION_UNKNOWN) model.deviceDegrees = (degrees + 45) / 90 * 90 % 360
            }
        }
        listener.enable()
        onDispose { listener.disable() }
    }
    val idle = model.work == Work.Idle
    // Space left over goes between the parts, so the shutter button stays in place when the settings are hidden.
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.weight(1f, fill = false).aspectRatio(3f / 4f).clip(RoundedCornerShape(12.dp))) {
            Preview(model)
            Status(model)
        }
        Spacer(Modifier.weight(0.01f))
        MenuHeader(model)
        if (model.menuOpen) Controls(model, idle)
        Spacer(Modifier.weight(0.01f))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val shot = model.lastShot
            Box(Modifier.size(56.dp)) {
                if (shot != null) {
                    Image(
                        shot.merged.asImageBitmap(), stringResource(R.string.last_photo),
                        Modifier.fillMaxSize().clip(CircleShape).clickable(enabled = idle) { model.reviewing = true },
                        contentScale = ContentScale.Crop,
                    )
                }
            }
            val ready = idle && model.status == CameraStatus.Ready && model.focusing == null
            val label = stringResource(R.string.shutter)
            Box(
                Modifier.size(80.dp).alpha(if (ready) 1f else 0.4f).border(4.dp, Color.White, CircleShape).padding(9.dp)
                    .clip(CircleShape).background(Color.White)
                    .clickable(enabled = ready, role = Role.Button) { model.shoot() }
                    .semantics { contentDescription = label },
            )
            Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                if (model.controller.hasTwoSides) {
                    IconButton({ model.switchCamera() }, Modifier.size(56.dp), enabled = idle) {
                        Icon(painterResource(R.drawable.ic_switch), stringResource(R.string.switch_camera), Modifier.size(30.dp), tint = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun Preview(model: CameraViewModel) {
    var surface by remember { mutableStateOf<SurfaceTexture?>(null) }
    var focus by remember { mutableStateOf<Offset?>(null) }
    var view by remember { mutableStateOf<TextureView?>(null) }
    val current = surface
    val currentView = view
    if (current != null && currentView != null) {
        LifecycleStartEffect(current) {
            // On the first draw after coming back, TextureView resets the picture buffer to its own size, which
            // stretches the preview. So open the camera, which sets the right size, only once that draw is done.
            var active = true
            currentView.viewTreeObserver.registerFrameCommitCallback {
                currentView.post { if (active) model.start(current) }
            }
            currentView.invalidate()
            onStopOrDispose {
                active = false
                model.stop()
            }
        }
    }
    LaunchedEffect(focus) {
        if (focus != null) {
            delay(1200)
            focus = null
        }
    }
    AndroidView(
        factory = {
            TextureView(it).apply {
                view = this
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { surface = s }
                    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = model.controller.fixPreviewSize(s)
                    override fun onSurfaceTextureUpdated(s: SurfaceTexture) = Unit
                    override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                        surface = null
                        return true
                    }
                }
            }
        },
        modifier = Modifier.fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures { p ->
                    val inPhoto = photoArea(model.ratio, size.toSize()).contains(p)
                    if (!inPhoto || model.work != Work.Idle || model.status != CameraStatus.Ready) return@detectTapGestures
                    if (model.picksFocus) {
                        val touched = model.points.minByOrNull { (it.on(size.toSize(), model.zoom) - p).getDistance() }
                            ?.takeIf { (it.on(size.toSize(), model.zoom) - p).getDistance() <= 24.dp.toPx() }
                        if (touched != null) model.removePoint(touched) else model.addPoint(p.x / size.width, p.y / size.height)
                    } else {
                        focus = p
                        model.controller.focusAt(p.x / size.width, p.y / size.height)
                    }
                }
            }
            .pointerInput(Unit) {
                detectTransformGestures { _, _, z, _ -> if (z != 1f && model.work == Work.Idle && model.focusing == null) model.changeZoom(z) }
            },
    )
    // Drawn on top instead of resizing the preview, which would stretch it for a moment.
    Canvas(Modifier.fillMaxSize()) {
        val area = photoArea(model.ratio, size)
        clipRect(area.left, area.top, area.right, area.bottom, ClipOp.Difference) { drawRect(Color(0xB3000000)) }
    }
    focus?.let { p ->
        Box(
            Modifier.offset { IntOffset(p.x.roundToInt() - 32.dp.roundToPx(), p.y.roundToInt() - 32.dp.roundToPx()) }
                .size(64.dp).border(2.dp, MaterialTheme.colorScheme.primary, CircleShape),
        )
    }
    if (model.picksFocus) FocusPoints(model)
}

/** Where the point is on a preview of size [view]. */
private fun FocusPoint.on(view: Size, zoom: Float) = Offset((0.5f + x * zoom) * view.width, (0.5f + y * zoom) * view.height)

/** The numbered points the user wants sharp, and what to do next. */
@Composable
private fun FocusPoints(model: CameraViewModel) {
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val view = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        for ((n, p) in model.points.withIndex()) FocusMark(p.on(view, model.zoom), "${n + 1}")
        model.focusing?.let { FocusMark(it.on(view, model.zoom), null) }
    }
    val note = model.focusNote
    LaunchedEffect(note) {
        if (note != null) {
            delay(3500)
            model.clearFocusNote()
        }
    }
    if (model.work != Work.Idle || model.status != CameraStatus.Ready) return
    val text = when {
        note == FocusNote.NotSharp -> stringResource(R.string.focus_failed)
        note is FocusNote.Full -> pluralStringResource(R.plurals.focus_full, note.most, note.most)
        model.focusing != null -> stringResource(R.string.focusing)
        model.points.isEmpty() -> stringResource(R.string.focus_hint)
        else -> null
    }
    Row(
        Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            if (text != null) {
                Text(
                    text, Modifier.background(Color(0x99000000), RoundedCornerShape(16.dp)).padding(12.dp, 6.dp),
                    color = Color.White, style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        if (model.points.isNotEmpty()) {
            Box(
                Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button) { model.clearPoints() }
                    .padding(vertical = 6.dp).background(Color(0x99000000), CircleShape).padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(stringResource(R.string.focus_clear), color = Color.White, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** A ring with its [number] below, so that the subject itself stays visible. Without a number it is still focusing. */
@Composable
private fun FocusMark(at: Offset, number: String?) {
    val colour = MaterialTheme.colorScheme.primary
    Box(
        Modifier.offset { IntOffset(at.x.roundToInt() - 24.dp.roundToPx(), at.y.roundToInt() - 24.dp.roundToPx()) }
            .size(48.dp).alpha(if (number == null) 0.6f else 1f).border(2.dp, colour, CircleShape),
    )
    if (number != null) {
        Box(
            Modifier.offset { IntOffset(at.x.roundToInt() - 10.dp.roundToPx(), at.y.roundToInt() + 14.dp.roundToPx()) }
                .size(20.dp).background(colour, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(number, color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** The part of the 3:4 preview that ends up in the photo. */
private fun photoArea(ratio: PhotoRatio, view: Size): Rect {
    // The preview has this shape already, apart from rounding.
    if (ratio == PhotoRatio.ThreeFour) return Rect(Offset.Zero, view)
    val (w, h) = ratio.within(view.width.toInt(), view.height.toInt())
    return Rect(Offset((view.width - w) / 2, (view.height - h) / 2), Size(w.toFloat(), h.toFloat()))
}

@Composable
private fun Status(model: CameraViewModel) {
    when (model.status) {
        CameraStatus.Unsupported -> return Box(Modifier.fillMaxSize().background(Color.Black)) {
            Message(stringResource(R.string.unsupported), null) {}
        }
        CameraStatus.Error -> return Box(Modifier.fillMaxSize().background(Color.Black)) {
            Message(stringResource(R.string.camera_error), stringResource(R.string.retry)) { model.retry() }
        }
        else -> Unit
    }
    Box(Modifier.fillMaxSize().padding(12.dp)) {
        val work = model.work
        val problem = model.problem
        val text = when {
            work == Work.Scanning -> stringResource(R.string.finding_focus)
            work is Work.Capturing ->
                if (work.takes > 1) stringResource(R.string.hold_still_count, work.take, work.takes) else stringResource(R.string.hold_still)
            work == Work.Checking -> stringResource(R.string.checking_eyes)
            work is Work.Merging -> stringResource(R.string.merging, work.percent)
            work == Work.Saving -> stringResource(R.string.saving)
            problem == Problem.Capture -> stringResource(R.string.capture_failed)
            problem == Problem.Save -> stringResource(R.string.save_failed)
            else -> null
        }
        if (text != null) {
            Row(
                Modifier.align(Alignment.Center).background(Color(0xCC000000), RoundedCornerShape(24.dp)).padding(20.dp, 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                if (work != Work.Idle) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(text, color = Color.White, style = MaterialTheme.typography.titleMedium)
            }
        }
        if (model.zoom != 1f) {
            Text(
                "%.1f×".format(model.zoom), color = Color.White,
                modifier = Modifier.align(Alignment.BottomCenter).background(Color(0x99000000), CircleShape).padding(12.dp, 6.dp),
            )
        }
    }
}

/** Shows or hides the settings. While they are hidden, it lists the ratio and the others that affect the photo or add files. */
@Composable
private fun MenuHeader(model: CameraViewModel) {
    val open = model.menuOpen
    // Not animated: that would resize the live preview on every frame.
    Row(
        Modifier.fillMaxWidth()
            .clickable(
                onClickLabel = stringResource(if (open) R.string.settings_hide else R.string.settings_show), role = Role.Button,
            ) { model.chooseMenuOpen(!open) }
            .heightIn(min = 48.dp).padding(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.settings), color = Color.White, style = MaterialTheme.typography.titleSmall)
        Text(
            if (open) "" else activeSettings(model), Modifier.weight(1f), color = Color.White.copy(alpha = 0.7f),
            textAlign = TextAlign.End, style = MaterialTheme.typography.bodyMedium,
        )
        // Points up to open, since the settings push the preview upwards.
        Icon(painterResource(R.drawable.ic_expand), null, Modifier.size(24.dp).rotate(if (open) 180f else 0f), tint = Color.White)
    }
}

@Composable
private fun activeSettings(model: CameraViewModel): String {
    // What the lens can do is unknown until the camera is ready. Assume the best, so the text does not flicker.
    val stack = model.focusStack && (model.status != CameraStatus.Ready || model.controller.canStackFocus)
    return listOfNotNull(
        model.ratio.label,
        if (model.frames == 1) null else if (model.range == 0) stringResource(R.string.range_auto) else "±${model.range}",
        pluralStringResource(R.plurals.shots, model.frames, model.frames),
        if (stack) stringResource(R.string.all_in_focus) else null,
        if (model.avoidBlinks && !stack) stringResource(R.string.avoid_blinks) else null,
        if (model.keepOriginals) stringResource(R.string.keep_originals) else null,
    ).joinToString(" · ")
}

@Composable
private fun Controls(model: CameraViewModel, enabled: Boolean) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).alpha(if (enabled) 1f else 0.5f)) {
        Setting(stringResource(R.string.ratio)) {
            for (r in PhotoRatio.entries) Choice(r.label, model.ratio == r, enabled) { model.chooseRatio(r) }
        }
        // A single shot has only the normal exposure.
        val several = model.frames > 1
        Setting(stringResource(R.string.range), Modifier.alpha(if (several) 1f else 0.4f)) {
            for (v in 0..3) {
                Choice(if (v == 0) stringResource(R.string.range_auto) else "±$v", model.range == v, enabled && several) { model.chooseRange(v) }
            }
        }
        Setting(stringResource(R.string.frames)) {
            for (v in listOf(1, 3, 5)) Choice("$v", model.frames == v, enabled) { model.chooseFrames(v) }
        }
        // Dimmed rather than hidden: hiding it would resize the preview each time the camera opens.
        val canStack = model.status == CameraStatus.Ready && model.controller.canStackFocus
        Toggle(
            stringResource(R.string.all_in_focus), model.focusStack && canStack, enabled && canStack, model::chooseFocusStack,
            Modifier.alpha(if (canStack) 1f else 0.4f),
        )
        // Focusing at several distances takes too long to repeat, and the eyes may come from another moment than the one chosen.
        val canRepeat = !(model.focusStack && canStack)
        Toggle(
            stringResource(R.string.avoid_blinks), model.avoidBlinks && canRepeat, enabled && canRepeat, model::chooseAvoidBlinks,
            Modifier.alpha(if (canRepeat) 1f else 0.4f),
        )
        Toggle(stringResource(R.string.keep_originals), model.keepOriginals, enabled, model::chooseOriginals)
        // Stays while it is on, so that it can be turned off without a card.
        if (model.hasCard || model.saveToCard) {
            Toggle(stringResource(R.string.save_to_card), model.saveToCard, enabled, model::chooseSaveToCard)
        }
    }
}

@Composable
private fun Toggle(label: String, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, enabled, Role.Switch, onValueChange = onChange),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color.White)
        Switch(on, null, enabled = enabled)
    }
}

@Composable
private fun Setting(label: String, modifier: Modifier = Modifier, choices: @Composable () -> Unit) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color.White)
        Row { choices() }
    }
}

@Composable
private fun Choice(text: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.heightIn(min = 48.dp).clip(CircleShape)
            .selectable(selected, enabled, Role.RadioButton, onClick = onClick)
            .padding(vertical = 7.dp)
            .background(if (selected) colors.primary else Color.Transparent, CircleShape)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (selected) colors.onPrimary else Color.White, style = MaterialTheme.typography.labelLarge)
    }
}
