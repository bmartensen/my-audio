package com.martensening.my_audio.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.martensening.my_audio.resources.Res
import com.martensening.my_audio.resources.action_close
import com.martensening.my_audio.resources.ic_close
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Editor beside or over the project, whose changes apply at once: a bottom sheet on phones, a panel at the right
 * edge on the desktop. Swiping down, a tap beside it, Back or Esc close it. [header] stays in view while [content]
 * scrolls. On the desktop, place it after the screen content in a filling box.
 */
@Composable
fun EditorSheet(
    onDismiss: () -> Unit,
    header: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    if (editorsInSidePanel) SidePanel(onDismiss, header, content) else BottomSheet(onDismiss, header, content)
}

/** The header of a sheet without actions of its own. */
@Composable
fun RowScope.SheetTitle(title: String) = Text(
    title,
    style = MaterialTheme.typography.titleLarge,
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
    modifier = Modifier.weight(1f).padding(start = 8.dp, top = 8.dp, bottom = 8.dp)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BottomSheet(
    onDismiss: () -> Unit,
    header: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val window = LocalWindowInfo.current.containerSize
    // In portrait the top of the project stays visible; in landscape the height is needed.
    val maxHeight = with(LocalDensity.current) { window.height.toDp() } * if (window.height > window.width) 0.88f else 1f
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        // Flatter than the default, which costs a row of settings on a phone.
        dragHandle = {
            Box(Modifier.padding(vertical = 12.dp).size(32.dp, 4.dp)
                .background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape))
        }
    ) {
        Column(Modifier.heightIn(max = maxHeight).imePadding()) {
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, bottom = 8.dp), content = header)
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .nestedScroll(KeepsSheetOpen)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
                content = content
            )
        }
    }
}

/** Scrolling past the end of the content, for example with a slider half caught, never drags the sheet away. */
private object KeepsSheetOpen : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) = available
    override suspend fun onPostFling(consumed: Velocity, available: Velocity) = available
}

@Composable
private fun SidePanel(
    onDismiss: () -> Unit,
    header: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val dismiss by rememberUpdatedState(onDismiss)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) { detectTapGestures { dismiss() } }
            .onKeyEvent { event ->
                (event.key == Key.Escape && event.type == KeyEventType.KeyDown).also { if (it) dismiss() }
            }
            .focusRequester(focus)
            .focusable(),
        contentAlignment = Alignment.CenterEnd
    ) {
        AnimatedVisibility(
            visibleState = remember { MutableTransitionState(false).apply { targetState = true } },
            enter = slideInHorizontally { it }
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shadowElevation = 12.dp,
                // Clicks between the controls stay in the panel.
                modifier = Modifier.fillMaxHeight().padding(start = 24.dp).widthIn(max = 440.dp)
                    .pointerInput(Unit) { detectTapGestures { } }
            ) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 8.dp)) {
                        header()
                        IconButton(onClick = onDismiss) {
                            Icon(painterResource(Res.drawable.ic_close), contentDescription = stringResource(Res.string.action_close))
                        }
                    }
                    Column(
                        modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                            .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
                        content = content
                    )
                }
            }
        }
    }
}
