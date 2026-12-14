package app.absentmotion.ui.editor

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import app.absentmotion.R
import app.absentmotion.editor.EditorState
import app.absentmotion.editor.KeyframeSelect
import app.absentmotion.editor.copyKeyframes
import app.absentmotion.editor.deleteSelectedKeyframes
import app.absentmotion.editor.deselectKeyframes
import app.absentmotion.editor.selectAllKeyframes
import app.absentmotion.ui.theme.Am

@Composable
internal fun RecordingKeyframeButton(
    state: EditorState,
    modifier: Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val secondary = if (enabled && app.absentmotion.ui.adaptive.deskLayout) Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press && (event.buttons.isSecondaryPressed || mac && event.keyboardModifiers.isCtrlPressed)) {
                    open = true
                    event.changes.forEach { it.consume() }
                }
            }
        }
    } else Modifier
    Box(modifier.then(secondary).then(if (enabled) Modifier.combinedClickable(onLongClick = { open = true }, onClick = onClick) else Modifier), Alignment.Center) {
        content()
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = Am.Field) {
            val layer = state.selected
            val keyCount = layer?.keyframeTimes(state.keyScope)?.size ?: 0
            val selectedHere = KeyframeSelect.active && KeyframeSelect.layerId == state.selectedId
            val colors = MenuDefaults.itemColors(textColor = Am.OnDark, disabledTextColor = Am.OnDark.copy(alpha = 0.38f))
            DropdownMenuItem(
                text = { Text(stringResource(R.string.keyframe_select_all)) },
                enabled = keyCount > 0,
                colors = colors,
                onClick = { state.selectAllKeyframes(); open = false },
            )
            if (selectedHere) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.keyframe_copy_selected)) },
                    colors = colors,
                    onClick = { state.copyKeyframes(); open = false },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.keyframe_delete_selected)) },
                    colors = colors,
                    onClick = { state.deleteSelectedKeyframes(); open = false },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.keyframe_deselect)) },
                    colors = colors,
                    onClick = { state.deselectKeyframes(); open = false },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.record_overwrite)) },
                trailingIcon = { if (state.settings.overwriteRecording) Text("✓", color = Am.Accent) },
                colors = colors,
                onClick = { state.settings.overwriteRecording = !state.settings.overwriteRecording; open = false },
            )
            if (app.absentmotion.ui.adaptive.deskLayout) ShortcutItems(app.absentmotion.desk.Shortcut.AddKeyframe, divider = true) { open = false }
        }
    }
}
