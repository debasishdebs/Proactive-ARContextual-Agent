package com.rokid.context.phone.ui.preview

import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.rokid.context.core.ui.components.BoxTap
import com.rokid.context.core.ui.components.FrameImage
import com.rokid.context.core.ui.components.LabelledBox
import com.rokid.context.phone.ui.memory.Zoom

/**
 * The photo in the Moment viewer: detection boxes over it (an eye at the top right hides them, on by default and kept for the session by the caller), and a full-screen icon at the top left that opens the same photo
 * edge to edge. The full-screen layer is a Dialog with its own zoom, so closing it returns to the view exactly as it was; its X (top left) and system Back both close it.
 */
@Composable
fun MomentPhoto(path: String, boxes: List<LabelledBox>, showBoxes: Boolean, onShowBoxes: (Boolean) -> Unit, modifier: Modifier = Modifier, onBoxTap: ((BoxTap) -> Unit)? = null) {
    var full by rememberSaveable(path) { mutableStateOf(false) }
    ZoomableFrame(path, modifier, boxes, showBoxes, onShowBoxes, onFullScreen = { full = true }, onBoxTap = onBoxTap)
    if (full) Dialog(onDismissRequest = { full = false }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        ImmersiveWhileShown()
        ZoomableFrame(path, Modifier.fillMaxSize().testTag("fullscreen_photo"), boxes, showBoxes, onShowBoxes, onClose = { full = false }, rounded = false, onBoxTap = onBoxTap)
    }
}

/** Hides the system bars of the dialog window it sits in (a swipe from the edge shows them briefly); the window goes with the dialog, so nothing is restored. */
@Composable
private fun ImmersiveWhileShown() {
    val view: View = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) WindowCompat.getInsetsController(window, view).apply {
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { }
    }
}

@OptIn(ExperimentalFoundationApi::class) // transformable(canPan) is experimental in foundation 1.7
@Composable
fun ZoomableFrame(
    path: String, modifier: Modifier, boxes: List<LabelledBox> = emptyList(), showBoxes: Boolean = true, onShowBoxes: (Boolean) -> Unit = {},
    onFullScreen: (() -> Unit)? = null, onClose: (() -> Unit)? = null, rounded: Boolean = true, onBoxTap: ((BoxTap) -> Unit)? = null,
) {
    var scale by remember(path) { mutableFloatStateOf(1f) }
    var offset by remember(path) { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = Zoom.clamp(scale * zoom)
        val next = offset + pan
        offset = if (scale == Zoom.MIN) Offset.Zero else Offset(Zoom.clampPan(next.x, scale, size.width.toFloat()), Zoom.clampPan(next.y, scale, size.height.toFloat()))
    }
    // Pan only once zoomed: at unit scale a one-finger drag belongs to the page's verticalScroll (device check D-E1;
    // in landscape the photo fills the viewport). Pinch still zooms at any scale. A double tap puts the photo back.
    Box(
        modifier.then(if (rounded) Modifier.clip(RoundedCornerShape(20.dp)) else Modifier).onSizeChanged { size = it }
            .transformable(transform, canPan = { scale > Zoom.MIN })
            .pointerInput(path) { detectTapGestures(onDoubleTap = { scale = Zoom.MIN; offset = Offset.Zero }) },
    ) {
        FrameImage(path, Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y }, boxes = if (showBoxes) boxes else emptyList(), onBoxTap = onBoxTap)
        // the controls stay put while the photo zooms
        if (onFullScreen != null) ViewerButton(Icons.Outlined.Fullscreen, "Full screen", Modifier.align(Alignment.TopStart), "fullscreen_open", onFullScreen)
        if (onClose != null) ViewerButton(Icons.Outlined.Close, "Close full screen", Modifier.align(Alignment.TopStart), "fullscreen_close", onClose)
        if (boxes.isNotEmpty()) ViewerButton(
            if (showBoxes) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff, if (showBoxes) "Hide boxes" else "Show boxes",
            Modifier.align(Alignment.TopEnd), "toggle_boxes", { onShowBoxes(!showBoxes) },
        )
    }
}

@Composable
private fun ViewerButton(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, modifier: Modifier, tag: String, onClick: () -> Unit) {
    IconButton(onClick, modifier.padding(8.dp).testTag(tag).background(Color.Black.copy(alpha = 0.45f), CircleShape)) { Icon(icon, contentDescription = description, tint = Color.White) }
}
