package app.absentmotion.ui.editor

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.absentmotion.R
import app.absentmotion.library.CustomCurveStore
import app.absentmotion.library.SavedCurve
import app.absentmotion.model.Easing
import app.absentmotion.platform.LocalContext
import app.absentmotion.platform.sheetDialogProperties
import app.absentmotion.ui.adaptive.deskLayout
import app.absentmotion.ui.editor.panels.CurveThumb
import app.absentmotion.ui.theme.Am

@Composable
internal fun CurveLibrarySheet(
    currentEasing: Easing,
    onApply: (Easing) -> Unit,
    onApplyAll: ((Easing) -> Unit)? = null,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val rev = CustomCurveStore.revision
    val customCurves = remember(rev) { CustomCurveStore.listCustom(context) }
    val builtIns = CustomCurveStore.builtInPresets
    val currentKey = currentEasing.toString()

    var newName by remember { mutableStateOf("") }
    var editingId by remember { mutableStateOf<String?>(null) }
    var editingName by remember { mutableStateOf("") }

    val savedToast = stringResource(R.string.curve_saved_toast)
    val exportedToast = stringResource(R.string.curve_exported_toast)
    val importEmptyToast = stringResource(R.string.curve_import_empty_toast)

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val listToExport = customCurves.ifEmpty { builtIns }
        val ok = runCatching {
            val json = CustomCurveStore.exportJson(listToExport)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
            } != null
        }.getOrDefault(false)
        if (ok) Toast.makeText(context, exportedToast, Toast.LENGTH_SHORT).show()
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val added = runCatching {
            val text = context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            CustomCurveStore.importJson(context, text)
        }.getOrDefault(0)
        val msg = if (added > 0) context.getString(R.string.curve_imported_toast, added) else importEmptyToast
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    Dialog(onClose, sheetDialogProperties()) {
        PhoneScreen(onDismiss = onClose, sheet = true) {
            Box(
                Modifier.fillMaxSize().clickable(interactionSource = null, indication = null, onClick = onClose).systemBarsPadding(),
                if (deskLayout) Alignment.Center else Alignment.BottomCenter,
            ) {
                Column(
                    Modifier.fillMaxWidth().clip(SheetShape).background(Am.Panel)
                        .clickable(interactionSource = null, indication = null) {}
                        .verticalScroll(rememberScrollState()).padding(16.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.curve_library_title), color = Am.OnDark, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                            Text(shortEasingSummary(currentEasing), Modifier.padding(top = 2.dp), color = Am.OnDarkDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Box(
                            Modifier.size(32.dp).clip(RoundedCornerShape(6.dp)).clickable(onClick = onClose),
                            Alignment.Center,
                        ) {
                            Icon(ChromeIcons.Close, stringResource(R.string.action_close), Modifier.size(18.dp), tint = Am.OnDarkDim)
                        }
                    }

                    // Save current curve bar
                    val saveShape = RoundedCornerShape(10.dp)
                    Row(
                        Modifier.fillMaxWidth().padding(top = 12.dp).clip(saveShape).background(Am.Field)
                            .border(1.dp, Am.Line, saveShape).padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CurveThumb(thumbIconFor(currentEasing), Am.Accent, Modifier.size(36.dp))
                        Box(
                            Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(6.dp))
                                .background(Am.Panel).border(1.dp, Am.Line, RoundedCornerShape(6.dp))
                                .padding(horizontal = 10.dp),
                            Alignment.CenterStart,
                        ) {
                            if (newName.isEmpty()) {
                                Text(stringResource(R.string.curve_name_hint), color = Am.OnDarkDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            BasicTextField(
                                value = newName,
                                onValueChange = { if (it.length <= 48) newName = it },
                                singleLine = true,
                                textStyle = TextStyle(color = Am.OnDark, fontSize = 13.sp),
                                cursorBrush = SolidColor(Am.Accent),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Box(
                            Modifier.height(34.dp).clip(RoundedCornerShape(6.dp)).background(Am.Accent)
                                .clickable {
                                    CustomCurveStore.saveCustom(context, newName, currentEasing)
                                    newName = ""
                                    Toast.makeText(context, savedToast, Toast.LENGTH_SHORT).show()
                                }
                                .padding(horizontal = 12.dp),
                            Alignment.Center,
                        ) {
                            Text(stringResource(R.string.curve_save_current), color = Am.OnAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }

                    // Saved custom curves
                    Text(
                        "${stringResource(R.string.curve_saved_section)} (${customCurves.size})",
                        Modifier.padding(top = 14.dp, bottom = 6.dp),
                        color = Am.OnDarkDim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    )
                    if (customCurves.isEmpty()) {
                        Text(
                            stringResource(R.string.curve_saved_empty),
                            Modifier.padding(bottom = 8.dp),
                            color = Am.OnDarkDim.copy(alpha = 0.75f), fontSize = 12.sp, lineHeight = 16.sp,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (curve in customCurves) {
                                val isEditing = editingId == curve.id
                                CurveCard(
                                    curve = curve,
                                    active = curve.easing == currentKey,
                                    editing = isEditing,
                                    editText = editingName,
                                    onEditText = { if (it.length <= 48) editingName = it },
                                    onStartRename = { editingId = curve.id; editingName = curve.name },
                                    onConfirmRename = {
                                        CustomCurveStore.renameCustom(context, curve.id, editingName)
                                        editingId = null
                                    },
                                    onApply = { onApply(curve.parsed()); onClose() },
                                    onApplyAll = onApplyAll?.let { applyAll -> { applyAll(curve.parsed()); onClose() } },
                                    onDelete = {
                                        if (editingId == curve.id) editingId = null
                                        CustomCurveStore.deleteCustom(context, curve.id)
                                    },
                                )
                            }
                        }
                    }

                    // Built-in pro tweening presets
                    Text(
                        stringResource(R.string.curve_builtin_section),
                        Modifier.padding(top = 14.dp, bottom = 6.dp),
                        color = Am.OnDarkDim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    )
                    val cols = if (deskLayout) 2 else 1
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (rowItems in builtIns.chunked(cols)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (curve in rowItems) {
                                    Box(Modifier.weight(1f)) {
                                        CurveCard(
                                            curve = curve,
                                            active = curve.easing == currentKey,
                                            editing = false,
                                            editText = "",
                                            onEditText = {},
                                            onStartRename = null,
                                            onConfirmRename = null,
                                            onApply = { onApply(curve.parsed()); onClose() },
                                            onApplyAll = onApplyAll?.let { applyAll -> { applyAll(curve.parsed()); onClose() } },
                                            onDelete = null,
                                        )
                                    }
                                }
                                if (rowItems.size < cols) Spacer(Modifier.weight(1f))
                            }
                        }
                    }

                    // Bottom Export / Import / Close row
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Action(stringResource(R.string.curve_import_json), Modifier.weight(1f)) {
                            importLauncher.launch(arrayOf("application/json", "*/*"))
                        }
                        Action(stringResource(R.string.curve_export_json), Modifier.weight(1f)) {
                            exportLauncher.launch("unbalanced-curves.json")
                        }
                        Action(stringResource(R.string.action_close), Modifier.weight(0.8f), primary = true, onClick = onClose)
                    }
                }
            }
        }
    }
}

@Composable
private fun CurveCard(
    curve: SavedCurve,
    active: Boolean,
    editing: Boolean,
    editText: String,
    onEditText: (String) -> Unit,
    onStartRename: (() -> Unit)?,
    onConfirmRename: (() -> Unit)?,
    onApply: () -> Unit,
    onApplyAll: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    val parsed = remember(curve.easing) { curve.parsed() }
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape)
            .background(if (active) Am.Chosen else Am.Field)
            .border(1.dp, if (active) Am.Accent else Am.Line, shape)
            .clickable(enabled = !editing, onClick = onApply)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CurveThumb(thumbIconFor(parsed), if (active) Am.Accent else Am.OnDark, Modifier.size(34.dp))
        Column(Modifier.weight(1f)) {
            if (editing) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        Modifier.weight(1f).height(28.dp).clip(RoundedCornerShape(4.dp))
                            .background(Am.Panel).border(1.dp, Am.Accent, RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp),
                        Alignment.CenterStart,
                    ) {
                        BasicTextField(
                            value = editText,
                            onValueChange = onEditText,
                            singleLine = true,
                            textStyle = TextStyle(color = Am.OnDark, fontSize = 12.sp),
                            cursorBrush = SolidColor(Am.Accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Box(
                        Modifier.height(28.dp).clip(RoundedCornerShape(4.dp)).background(Am.Accent)
                            .clickable { onConfirmRename?.invoke() }.padding(horizontal = 8.dp),
                        Alignment.Center,
                    ) {
                        Text(stringResource(R.string.ok), color = Am.OnAccent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            } else {
                Text(curve.name, color = Am.OnDark, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(shortEasingSummary(parsed), color = Am.OnDarkDim, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (!editing) {
            if (onApplyAll != null) {
                Box(
                    Modifier.height(26.dp).clip(RoundedCornerShape(5.dp)).background(Am.Button)
                        .clickable(onClick = onApplyAll).padding(horizontal = 8.dp),
                    Alignment.Center,
                ) {
                    Text(stringResource(R.string.graph_apply_all_short), color = Am.OnDark, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                }
            }
            if (onStartRename != null) {
                Box(
                    Modifier.size(28.dp).clip(RoundedCornerShape(5.dp)).background(Am.Button.copy(alpha = 0.65f))
                        .clickable(onClick = onStartRename),
                    Alignment.Center,
                ) {
                    Icon(ChromeIcons.Pencil, stringResource(R.string.rename), Modifier.size(14.dp), tint = Am.OnDarkDim)
                }
            }
            if (onDelete != null) {
                Box(
                    Modifier.size(28.dp).clip(RoundedCornerShape(5.dp)).background(Am.Button.copy(alpha = 0.65f))
                        .clickable(onClick = onDelete),
                    Alignment.Center,
                ) {
                    Icon(ChromeIcons.Trash, stringResource(R.string.delete), Modifier.size(14.dp), tint = Am.OnDarkDim)
                }
            }
        }
    }
}

private fun thumbIconFor(easing: Easing): Easing =
    if (easing.type == "linear") Easing("cubicBezier", listOf(0.25f, 0.25f, 0.75f, 0.75f)) else easing

internal fun shortEasingSummary(easing: Easing): String = when (easing.type) {
    "linear" -> "Linear"
    "cubicBezier" -> if (easing.p.size >= 4) {
        "Bezier (${fmt2(easing.p[0])}, ${fmt2(easing.p[1])}, ${fmt2(easing.p[2])}, ${fmt2(easing.p[3])})"
    } else "Bezier"
    "elastic" -> "Elastic"
    "bounce" -> "Bounce"
    "step" -> "Step"
    "cyclic" -> "Cyclic"
    "random" -> "Random"
    else -> easing.type
}

private fun fmt2(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)
