package app.absentmotion.ui.editor

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.absentmotion.R
import app.absentmotion.editor.EditorState
import app.absentmotion.editor.Physics2DMode
import app.absentmotion.editor.Physics2DPreset
import app.absentmotion.editor.Physics2DSettings
import app.absentmotion.editor.Physics2DTarget
import app.absentmotion.editor.Rig2D
import app.absentmotion.model.Layer
import app.absentmotion.model.shownName
import app.absentmotion.platform.LocalContext
import app.absentmotion.platform.sheetDialogProperties
import app.absentmotion.ui.adaptive.deskLayout
import app.absentmotion.ui.editor.panels.RampChip
import app.absentmotion.ui.theme.Am

@Composable
internal fun Rig2DSheet(state: EditorState, layer: Layer, onClose: () -> Unit) {
    val context = LocalContext.current
    val existingIk = remember(state.scene, layer.id) { Rig2D.findIkBindingForLayer(state.scene, layer.id) }
    var tab by remember(layer.id) { mutableIntStateOf(if (existingIk != null && existingIk.targetId == layer.id) 1 else 0) }

    // Tab 0: 2D Secondary Physics state
    val hasParent = layer.node["parent"]?.toLongOrNull()?.let { state.scene.layer(it) } != null
    var mode by remember(layer.id, hasParent) { mutableStateOf(if (hasParent) Physics2DMode.ParentFollowThrough else Physics2DMode.SelfSpring) }
    var target by remember(layer.id) { mutableStateOf(Physics2DTarget.Rotation) }
    var stiffness by remember(layer.id) { mutableStateOf(Physics2DPreset.SoftHair.stiffness) }
    var damping by remember(layer.id) { mutableStateOf(Physics2DPreset.SoftHair.damping) }
    var strength by remember(layer.id) { mutableStateOf(Physics2DPreset.SoftHair.strength) }
    var delayMs by remember(layer.id) { mutableIntStateOf(Physics2DPreset.SoftHair.delayMs) }
    val hasBackup = remember(layer.node, target) { Rig2D.hasPhysicsBackup(layer, target) }

    // Tab 1: 2-Bone IK state
    val candidateLayers = remember(state.scene) {
        state.scene.layers.filter { it.kind !in setOf("audio", "camera", "light") }
    }
    var upperId by remember(layer.id) { mutableStateOf(existingIk?.upperId ?: layer.id) }
    var lowerId by remember(layer.id) {
        mutableStateOf(
            existingIk?.lowerId
                ?: candidateLayers.firstOrNull { it.node["parent"]?.toLongOrNull() == layer.id }?.id
                ?: candidateLayers.firstOrNull { it.id != layer.id }?.id
                ?: layer.id,
        )
    }
    var endId by remember(layer.id) {
        mutableStateOf(
            existingIk?.endId
                ?: candidateLayers.firstOrNull { it.node["parent"]?.toLongOrNull() == lowerId && it.id != upperId }?.id,
        )
    }
    var flipBend by remember(layer.id) { mutableStateOf(existingIk?.flipBend ?: false) }

    // Tab 2: Aim / Look-At state
    var aimTargetId by remember(layer.id) { mutableStateOf(candidateLayers.firstOrNull { it.id != layer.id }?.id) }
    var aimOffset by remember(layer.id) { mutableStateOf(0f) }

    val stiffnessOptions = listOf(40f, 65f, 100f, 150f, 220f)
    val dampingOptions = listOf(3.5f, 5.5f, 8f, 12f, 18f)
    val strengthOptions = listOf(0.5f, 1.0f, 1.5f, 2.2f)
    val delayOptions = listOf(0, 40, 80, 140, 200)
    val offsetOptions = listOf(0f, 90f, -90f, 180f)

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
                    Text(stringResource(R.string.rig2d_title), color = Am.OnDark, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(layer.shownName(), Modifier.padding(top = 2.dp), color = Am.OnDarkDim, fontSize = 13.sp, maxLines = 1)

                    Row(Modifier.fillMaxWidth().height(34.dp).padding(top = 10.dp), Arrangement.spacedBy(6.dp)) {
                        RampChip(stringResource(R.string.rig2d_tab_physics), true, tab == 0, Modifier.weight(1f)) { tab = 0 }
                        RampChip(stringResource(R.string.rig2d_tab_ik), true, tab == 1, Modifier.weight(1f)) { tab = 1 }
                        RampChip(stringResource(R.string.rig2d_tab_aim), true, tab == 2, Modifier.weight(1f)) { tab = 2 }
                    }

                    when (tab) {
                        0 -> {
                            Text(stringResource(R.string.loop_mode), Modifier.padding(top = 12.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(34.dp).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                RampChip(stringResource(R.string.rig2d_mode_parent), hasParent, mode == Physics2DMode.ParentFollowThrough, Modifier.weight(1f)) {
                                    mode = Physics2DMode.ParentFollowThrough
                                }
                                RampChip(stringResource(R.string.rig2d_mode_self), true, mode == Physics2DMode.SelfSpring, Modifier.weight(1f)) {
                                    mode = Physics2DMode.SelfSpring
                                }
                            }
                            if (!hasParent) {
                                Text(stringResource(R.string.rig2d_no_parent_hint), Modifier.padding(top = 6.dp), color = Am.OnDarkDim, fontSize = 11.sp, lineHeight = 15.sp)
                            }

                            Text(stringResource(R.string.rig2d_target_prop), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(34.dp).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                RampChip(stringResource(R.string.history_rotation), true, target == Physics2DTarget.Rotation, Modifier.weight(1f)) { target = Physics2DTarget.Rotation }
                                RampChip(stringResource(R.string.history_position), true, target == Physics2DTarget.Position, Modifier.weight(1f)) { target = Physics2DTarget.Position }
                                RampChip(stringResource(R.string.rig2d_target_squash), true, target == Physics2DTarget.SquashStretch, Modifier.weight(1f)) { target = Physics2DTarget.SquashStretch }
                            }

                            Text(stringResource(R.string.rig2d_preset), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(34.dp).horizontalScroll(rememberScrollState()).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                fun pickPreset(p: Physics2DPreset) {
                                    stiffness = p.stiffness; damping = p.damping; strength = p.strength; delayMs = p.delayMs
                                }
                                RampChip(stringResource(R.string.rig2d_preset_hair), true, stiffness == Physics2DPreset.SoftHair.stiffness && damping == Physics2DPreset.SoftHair.damping) { pickPreset(Physics2DPreset.SoftHair) }
                                RampChip(stringResource(R.string.rig2d_preset_ribbon), true, stiffness == Physics2DPreset.BouncyRibbon.stiffness && damping == Physics2DPreset.BouncyRibbon.damping) { pickPreset(Physics2DPreset.BouncyRibbon) }
                                RampChip(stringResource(R.string.rig2d_preset_cloth), true, stiffness == Physics2DPreset.HeavyCloth.stiffness && damping == Physics2DPreset.HeavyCloth.damping) { pickPreset(Physics2DPreset.HeavyCloth) }
                                RampChip(stringResource(R.string.rig2d_preset_snappy), true, stiffness == Physics2DPreset.SnappyOvershoot.stiffness && damping == Physics2DPreset.SnappyOvershoot.damping) { pickPreset(Physics2DPreset.SnappyOvershoot) }
                            }

                            Text(stringResource(R.string.bone_stiffness), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(32.dp).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                for (v in stiffnessOptions) RampChip("${v.toInt()}", true, stiffness == v, Modifier.weight(1f)) { stiffness = v }
                            }

                            Text(stringResource(R.string.bone_damping), Modifier.padding(top = 8.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(32.dp).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                for (v in dampingOptions) RampChip(if (v % 1f == 0f) "${v.toInt()}" else "$v", true, damping == v, Modifier.weight(1f)) { damping = v }
                            }

                            Text(stringResource(R.string.rig2d_strength), Modifier.padding(top = 8.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(32.dp).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                for (v in strengthOptions) RampChip("${v}x", true, strength == v, Modifier.weight(1f)) { strength = v }
                            }

                            Text(stringResource(R.string.bone_delay), Modifier.padding(top = 8.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(32.dp).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                for (v in delayOptions) RampChip(if (v == 0) "0" else "${v}ms", true, delayMs == v, Modifier.weight(1f)) { delayMs = v }
                            }

                            Row(Modifier.fillMaxWidth().padding(top = 16.dp), Arrangement.spacedBy(8.dp)) {
                                Action(stringResource(R.string.cancel), Modifier.weight(1f), onClick = onClose)
                                if (hasBackup) {
                                    Action(stringResource(R.string.rig2d_reset_physics), Modifier.weight(1f)) {
                                        state.edit { s -> s.update(layer.id) { Rig2D.removePhysics(it, target) } }
                                        onClose()
                                    }
                                }
                                Action(stringResource(R.string.apply), Modifier.weight(1f), primary = true) {
                                    val settings = Physics2DSettings(mode, target, stiffness, damping, strength, delayMs)
                                    state.edit { s -> Rig2D.applySecondaryPhysics(s, layer.id, settings) }
                                    onClose()
                                }
                            }
                        }

                        1 -> {
                            if (existingIk != null) {
                                val uName = state.scene.layer(existingIk.upperId)?.shownName() ?: "#${existingIk.upperId}"
                                val lName = state.scene.layer(existingIk.lowerId)?.shownName() ?: "#${existingIk.lowerId}"
                                val tName = state.scene.layer(existingIk.targetId)?.shownName() ?: "#${existingIk.targetId}"
                                Text(stringResource(R.string.rig2d_ik_active), Modifier.padding(top = 12.dp), color = Am.Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                Text("$uName → $lName → $tName", Modifier.padding(top = 2.dp), color = Am.OnDark, fontSize = 12.sp)
                                Row(Modifier.fillMaxWidth().height(34.dp).padding(top = 10.dp), Arrangement.spacedBy(6.dp)) {
                                    RampChip(stringResource(R.string.rig2d_ik_flip), true, flipBend, Modifier.weight(1f)) { flipBend = !flipBend }
                                }
                                Row(Modifier.fillMaxWidth().padding(top = 12.dp), Arrangement.spacedBy(8.dp)) {
                                    Action(stringResource(R.string.cancel), Modifier.weight(1f), onClick = onClose)
                                    Action(stringResource(R.string.rig2d_ik_solve), Modifier.weight(1f), primary = true) {
                                        state.edit { s -> Rig2D.solveAndBakeIk(s, existingIk.targetId, flipBend) }
                                        onClose()
                                    }
                                }
                            } else {
                                Text(stringResource(R.string.rig2d_ik_upper), Modifier.padding(top = 12.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                                Row(Modifier.fillMaxWidth().height(34.dp).horizontalScroll(rememberScrollState()).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                    for (cand in candidateLayers) {
                                        RampChip(cand.shownName(), true, cand.id == upperId) {
                                            upperId = cand.id
                                            if (lowerId == cand.id) {
                                                lowerId = candidateLayers.firstOrNull { it.id != cand.id }?.id ?: cand.id
                                            }
                                            if (endId == cand.id || endId == lowerId) endId = null
                                        }
                                    }
                                }

                                Text(stringResource(R.string.rig2d_ik_lower), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                                Row(Modifier.fillMaxWidth().height(34.dp).horizontalScroll(rememberScrollState()).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                    for (cand in candidateLayers.filter { it.id != upperId }) {
                                        RampChip(cand.shownName(), true, cand.id == lowerId) {
                                            lowerId = cand.id
                                            if (endId == cand.id) endId = null
                                        }
                                    }
                                }

                                Text(stringResource(R.string.rig2d_ik_end), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                                Row(Modifier.fillMaxWidth().height(34.dp).horizontalScroll(rememberScrollState()).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                    RampChip(stringResource(R.string.rig2d_ik_none), true, endId == null) { endId = null }
                                    for (cand in candidateLayers.filter { it.id != upperId && it.id != lowerId }) {
                                        RampChip(cand.shownName(), true, cand.id == endId) { endId = cand.id }
                                    }
                                }

                                Row(Modifier.fillMaxWidth().height(34.dp).padding(top = 10.dp), Arrangement.spacedBy(6.dp)) {
                                    RampChip(stringResource(R.string.rig2d_ik_flip), true, flipBend, Modifier.weight(1f)) { flipBend = !flipBend }
                                }

                                val canCreate = upperId != lowerId && state.scene.layer(upperId) != null && state.scene.layer(lowerId) != null
                                val targetBaseName = (endId?.let { state.scene.layer(it)?.shownName() } ?: state.scene.layer(lowerId)?.shownName() ?: "IK")
                                val targetLabel = stringResource(R.string.rig2d_ik_target_name, targetBaseName)
                                val createdMsg = stringResource(R.string.rig2d_ik_created_hint)
                                Row(Modifier.fillMaxWidth().padding(top = 16.dp), Arrangement.spacedBy(8.dp)) {
                                    Action(stringResource(R.string.cancel), Modifier.weight(1f), onClick = onClose)
                                    Action(stringResource(R.string.rig2d_ik_create), Modifier.weight(1f), primary = true, enabled = canCreate) {
                                        var createdTargetId: Long? = null
                                        state.edit { s ->
                                            val created = Rig2D.createTwoBoneIkRig(s, upperId, lowerId, endId, state.sampleMs, flipBend, targetLabel)
                                                ?: return@edit s
                                            createdTargetId = created.second
                                            Rig2D.solveAndBakeIk(created.first, created.second)
                                        }
                                        createdTargetId?.let {
                                            state.selectedId = it
                                            Toast.makeText(context, createdMsg, Toast.LENGTH_LONG).show()
                                        }
                                        onClose()
                                    }
                                }
                            }
                        }

                        else -> {
                            val targets = candidateLayers.filter { it.id != layer.id }
                            Text(stringResource(R.string.rig2d_aim_target), Modifier.padding(top = 12.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(34.dp).horizontalScroll(rememberScrollState()).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                for (cand in targets) {
                                    RampChip(cand.shownName(), true, cand.id == aimTargetId) { aimTargetId = cand.id }
                                }
                            }

                            Text(stringResource(R.string.rig2d_aim_offset), Modifier.padding(top = 10.dp), color = Am.OnDarkDim, fontSize = 12.sp)
                            Row(Modifier.fillMaxWidth().height(32.dp).padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
                                for (deg in offsetOptions) RampChip("${deg.toInt()}°", true, aimOffset == deg, Modifier.weight(1f)) { aimOffset = deg }
                            }

                            Spacer(Modifier.height(6.dp))
                            Row(Modifier.fillMaxWidth().padding(top = 12.dp), Arrangement.spacedBy(8.dp)) {
                                Action(stringResource(R.string.cancel), Modifier.weight(1f), onClick = onClose)
                                Action(stringResource(R.string.rig2d_aim_apply), Modifier.weight(1f), primary = true, enabled = aimTargetId != null) {
                                    aimTargetId?.let { tid ->
                                        state.edit { s -> Rig2D.applyAimConstraint(s, layer.id, tid, aimOffset) }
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
