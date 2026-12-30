package app.absentmotion.ui.editor

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.absentmotion.R
import app.absentmotion.editor.EditorState
import app.absentmotion.editor.ExpressionEngine
import app.absentmotion.editor.addSliderControlLayer
import app.absentmotion.model.Layer
import app.absentmotion.model.NumberRef
import app.absentmotion.model.PropRef
import app.absentmotion.model.floats
import app.absentmotion.model.shownName
import app.absentmotion.model.valueAt
import app.absentmotion.platform.LocalContext
import app.absentmotion.platform.sheetDialogProperties
import app.absentmotion.ui.adaptive.deskLayout
import app.absentmotion.ui.editor.panels.RampChip
import app.absentmotion.ui.theme.Am

private data class PropChoice(val label: String, val target: NumberRef)

@Composable
internal fun ExpressionSheet(state: EditorState, layer: Layer, onClose: () -> Unit) {
    val context = LocalContext.current
    val posLabel = stringResource(R.string.history_position)
    val rotLabel = stringResource(R.string.history_rotation)
    val scaleLabel = stringResource(R.string.history_size)
    val opacityLabel = stringResource(R.string.history_opacity)

    val choices = remember(layer.id, posLabel, rotLabel, scaleLabel, opacityLabel) {
        listOf(
            PropChoice("$posLabel X", NumberRef(PropRef.Location, 0)),
            PropChoice("$posLabel Y", NumberRef(PropRef.Location, 1)),
            PropChoice(rotLabel, NumberRef(PropRef.Rotation, 0)),
            PropChoice("$scaleLabel X", NumberRef(PropRef.Scale, 0)),
            PropChoice("$scaleLabel Y", NumberRef(PropRef.Scale, 1)),
            PropChoice(opacityLabel, NumberRef(PropRef.Opacity, 0)),
        )
    }

    var choiceIdx by remember(layer.id) { mutableIntStateOf(2) } // default Rotation (super common for tweening!)
    val selectedTarget = choices[choiceIdx].target
    val existingExpr = remember(layer.node, selectedTarget) { ExpressionEngine.expressionFor(layer, selectedTarget) }
    val existingLink = remember(layer.node, selectedTarget) { ExpressionEngine.activeLink(layer, selectedTarget) }

    var tab by remember(layer.id) { mutableIntStateOf(if (existingLink != null && existingExpr == null) 1 else 0) }
    var formula by remember(layer.id, selectedTarget) { mutableStateOf(existingExpr ?: "wiggle(2.5, 18)") }
    val syntaxError = remember(formula) { ExpressionEngine.validate(formula) }

    val sliderLayers = remember(state.scene) { ExpressionEngine.sliderControlLayers(state.scene) }
    var sliderLayerId by remember(sliderLayers, existingLink) {
        mutableStateOf(
            existingLink?.layer?.takeIf { id -> sliderLayers.any { it.first.id == id } }
                ?: sliderLayers.firstOrNull()?.first?.id,
        )
    }
    var sliderChannel by remember(existingLink) {
        val ch = existingLink?.source?.ref?.name?.removePrefix("slider")?.toIntOrNull()?.coerceIn(1, 4) ?: 1
        mutableIntStateOf(ch)
    }
    var multiply by remember(existingLink) { mutableStateOf(existingLink?.multiply ?: 1f) }
    var delaySec by remember(existingLink) { mutableStateOf(existingLink?.delay ?: 0f) }

    val multiplyOptions = listOf(-2f, -1f, 0.5f, 1f, 2f, 5f, 10f, 45f)
    val delayOptions = listOf(0f, 0.05f, 0.1f, 0.2f, 0.5f)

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
                    Text(stringResource(R.string.expr_title), color = Am.OnDark, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(layer.shownName(), Modifier.padding(top = 2.dp), color = Am.OnDarkDim, fontSize = 13.sp, maxLines = 1)

                    Text(stringResource(R.string.expr_property), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                    val activeTargets = remember(layer.node, choices) {
                        choices.filter { c ->
                            ExpressionEngine.expressionFor(layer, c.target) != null || ExpressionEngine.activeLink(layer, c.target) != null
                        }.mapTo(HashSet()) { it.target }
                    }
                    Row(Modifier.fillMaxWidth().height(34.dp).horizontalScroll(rememberScrollState()).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                        choices.forEachIndexed { idx, c ->
                            val tag = if (c.target in activeTargets) "${c.label} •" else c.label
                            RampChip(tag, true, idx == choiceIdx) { choiceIdx = idx }
                        }
                    }

                    Row(Modifier.fillMaxWidth().height(34.dp).padding(top = 10.dp), Arrangement.spacedBy(6.dp)) {
                        RampChip(stringResource(R.string.expr_tab_formula), true, tab == 0, Modifier.weight(1f)) { tab = 0 }
                        RampChip(stringResource(R.string.expr_tab_slider), true, tab == 1, Modifier.weight(1f)) { tab = 1 }
                    }

                    if (tab == 0) {
                        val boxShape = RoundedCornerShape(8.dp)
                        Box(
                            Modifier.fillMaxWidth().padding(top = 10.dp).heightIn(min = 56.dp)
                                .clip(boxShape).background(Am.Field)
                                .border(1.dp, if (syntaxError == null) Am.Line else Am.Accent, boxShape)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            if (formula.isEmpty()) {
                                Text(stringResource(R.string.expr_formula_hint), color = Am.OnDarkDim, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                            }
                            BasicTextField(
                                value = formula,
                                onValueChange = { formula = it },
                                textStyle = TextStyle(color = Am.OnDark, fontSize = 13.sp, fontFamily = FontFamily.Monospace),
                                cursorBrush = SolidColor(Am.Accent),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Text(
                            syntaxError ?: stringResource(R.string.expr_valid),
                            Modifier.padding(top = 4.dp),
                            color = if (syntaxError == null) Am.OnDarkDim else Am.Accent,
                            fontSize = 11.sp,
                        )

                        Text(stringResource(R.string.expr_presets), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                        Row(Modifier.fillMaxWidth().height(34.dp).horizontalScroll(rememberScrollState()).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                            for (preset in ExpressionEngine.presets) {
                                RampChip(preset.label, true, formula.trim() == preset.formula) { formula = preset.formula }
                            }
                        }

                        Text(stringResource(R.string.expr_syntax_note), Modifier.padding(top = 8.dp), color = Am.OnDarkDim, fontSize = 11.sp, lineHeight = 15.sp)

                        Row(Modifier.fillMaxWidth().padding(top = 14.dp), Arrangement.spacedBy(8.dp)) {
                            Action(stringResource(R.string.cancel), Modifier.weight(1f), onClick = onClose)
                            if (existingExpr != null) {
                                Action(stringResource(R.string.expr_remove), Modifier.weight(1f)) {
                                    state.edit { s -> ExpressionEngine.removeExpression(s, layer.id, selectedTarget) }
                                    onClose()
                                }
                            } else {
                                Action(stringResource(R.string.expr_sync_all), Modifier.weight(1f)) {
                                    state.edit { s -> ExpressionEngine.recalculateAll(s) }
                                    onClose()
                                }
                            }
                            Action(stringResource(R.string.apply), Modifier.weight(1f), primary = true, enabled = syntaxError == null) {
                                val res = ExpressionEngine.applyExpression(state.scene, layer.id, selectedTarget, formula)
                                res.onSuccess { updated ->
                                    state.edit { updated }
                                    onClose()
                                }.onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Expression error", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    } else {
                        if (sliderLayers.isEmpty()) {
                            Text(stringResource(R.string.expr_slider_none), Modifier.padding(top = 12.dp), color = Am.OnDarkDim, fontSize = 12.sp, lineHeight = 16.sp)
                            Row(Modifier.fillMaxWidth().padding(top = 14.dp), Arrangement.spacedBy(8.dp)) {
                                Action(stringResource(R.string.cancel), Modifier.weight(1f), onClick = onClose)
                                Action(stringResource(R.string.expr_slider_create), Modifier.weight(1f), primary = true) {
                                    val newId = state.addSliderControlLayer(select = false)
                                    sliderLayerId = newId
                                }
                            }
                        } else {
                            Text(stringResource(R.string.expr_slider_control_layer), Modifier.padding(top = 12.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(34.dp).horizontalScroll(rememberScrollState()).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                for ((ctrl, _) in sliderLayers) {
                                    RampChip(ctrl.shownName(), true, ctrl.id == sliderLayerId) { sliderLayerId = ctrl.id }
                                }
                            }

                            Text(stringResource(R.string.expr_slider_channel), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(34.dp).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                for (n in 1..4) RampChip("Slider $n", true, sliderChannel == n, Modifier.weight(1f)) { sliderChannel = n }
                            }

                            Text(stringResource(R.string.expr_slider_multiply), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(32.dp).horizontalScroll(rememberScrollState()).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                for (m in multiplyOptions) {
                                    val lbl = if (m % 1f == 0f) "${m.toInt()}x" else "${m}x"
                                    RampChip(lbl, true, multiply == m) { multiply = m }
                                }
                            }

                            Text(stringResource(R.string.expr_slider_delay), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(32.dp).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                for (d in delayOptions) {
                                    RampChip(if (d == 0f) "0s" else "${d}s", true, delaySec == d, Modifier.weight(1f)) { delaySec = d }
                                }
                            }

                            Text(stringResource(R.string.expr_slider_live_note), Modifier.padding(top = 8.dp), color = Am.OnDarkDim, fontSize = 11.sp, lineHeight = 15.sp)

                            Row(Modifier.fillMaxWidth().padding(top = 14.dp), Arrangement.spacedBy(8.dp)) {
                                Action(stringResource(R.string.cancel), Modifier.weight(1f), onClick = onClose)
                                if (existingLink != null) {
                                    Action(stringResource(R.string.expr_slider_unlink), Modifier.weight(1f)) {
                                        state.edit { s -> ExpressionEngine.unlinkValue(s, layer.id, selectedTarget) }
                                        onClose()
                                    }
                                }
                                Action(stringResource(R.string.expr_slider_link), Modifier.weight(1f), primary = true, enabled = sliderLayerId != null) {
                                    val cid = sliderLayerId ?: return@Action
                                    val defaults = ExpressionEngine.defaultVectorFor(state.scene, selectedTarget.ref)
                                    val localLayer = layer.at(state.sampleMs, state.scene.fps)
                                    val curVec = floats(localLayer.element(selectedTarget.ref)?.valueAt(localLayer.t), defaults)
                                    val baseOffset = curVec.getOrElse(selectedTarget.component) { defaults.getOrElse(selectedTarget.component) { 0f } }
                                    state.edit { s ->
                                        ExpressionEngine.linkToMasterSlider(
                                            scene = s,
                                            layerId = layer.id,
                                            target = selectedTarget,
                                            sliderLayerId = cid,
                                            sliderNumber = sliderChannel,
                                            multiply = multiply,
                                            add = baseOffset,
                                            delaySec = delaySec,
                                        )
                                    }
                                    onClose()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
