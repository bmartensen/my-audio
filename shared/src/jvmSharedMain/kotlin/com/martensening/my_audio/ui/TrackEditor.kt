package com.martensening.my_audio.ui

import com.martensening.my_audio.resources.Res
import com.martensening.my_audio.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import com.martensening.my_audio.audio.NativeAudio
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.key
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import com.martensening.my_audio.data.EffectLibrary
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.martensening.my_audio.data.ChainPresetLibrary
import com.martensening.my_audio.data.EffectSlot
import com.martensening.my_audio.data.NormalizeEffect
import com.martensening.my_audio.data.ReverbEffect
import com.martensening.my_audio.data.TonePreset
import com.martensening.my_audio.data.Track
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

/** Formats a linear gain as dB, e.g. "+2 dB", "−6 dB", "−∞ dB". */
fun formatGainDb(gain: Float): String {
    if (gain <= 0f) return "−∞ dB"
    val db = (20 * log10(gain)).roundToInt()
    return when {
        db > 0 -> "+$db dB"
        db < 0 -> "−${abs(db)} dB"
        else -> "0 dB"
    }
}

private fun Float.roundTo(step: Float) = (this / step).roundToInt() * step

/** Formats a pan position as "L 40", "Centre" or "R 40". */
@Composable
private fun panText(pan: Float): String {
    val percent = (abs(pan) * 100).roundToInt()
    return when {
        percent == 0 -> stringResource(Res.string.track_pan_center)
        pan < 0 -> formatResource(Res.string.track_pan_left, percent)
        else -> formatResource(Res.string.track_pan_right, percent)
    }
}

/** What the header of a track or master editor offers besides the name; see [EditorHeader]. */
class EditorTransport(
    val playing: Boolean,
    /** Null hides Play, e.g. while nothing is recorded yet. */
    val onPlay: (() -> Unit)?,
    val playEnabled: Boolean,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val onUndo: () -> Unit,
    val onRedo: () -> Unit
)

/** Play, [title], further [actions] and undo: what is needed while listening and adjusting stays in view. */
@Composable
private fun RowScope.EditorHeader(
    transport: EditorTransport,
    audition: EffectAudition,
    title: @Composable RowScope.() -> Unit,
    actions: @Composable () -> Unit = {}
) {
    transport.onPlay?.let { onPlay ->
        FilledTonalIconButton(
            onClick = {
                // The project and an audition would sound on top of each other.
                audition.stop()
                onPlay()
            },
            enabled = transport.playEnabled,
            modifier = Modifier.padding(end = 12.dp)
        ) {
            Icon(painterResource(if (transport.playing) Res.drawable.ic_stop else Res.drawable.ic_play),
                contentDescription = stringResource(if (transport.playing) Res.string.action_stop else Res.string.action_play))
        }
    }
    title()
    actions()
    // Like in the project's top bar, Redo appears to the left, so Undo keeps its place.
    if (transport.canRedo) {
        IconButton(onClick = transport.onRedo) {
            Icon(painterResource(Res.drawable.ic_redo), contentDescription = stringResource(Res.string.action_redo))
        }
    }
    IconButton(onClick = transport.onUndo, enabled = transport.canUndo) {
        Icon(painterResource(Res.drawable.ic_undo), contentDescription = stringResource(Res.string.action_undo))
    }
}

/**
 * The options of a track in signal order: the input stage (clean-up, normalisation and timing), the effect chain
 * and the channel (volume, panorama). Every effect can be switched off while keeping its values. Each change goes
 * to [onEdit] at once and is rendered into the mix.
 */
@Composable
fun TrackEditor(
    track: Track,
    onEdit: ((Track) -> Track) -> Unit,
    onSolo: () -> Unit,
    onDismiss: () -> Unit,
    transport: EditorTransport,
    library: EffectLibrary,
    /** Changes with undo and redo, which replace the values shown here; see [ProjectUiState.historyRevision]. */
    revision: Int = 0,
    auditionSource: AuditionSource = SampleAuditionSource,
    /** The current route's calibration, which an uncalibrated take can adopt. */
    calibratedLatencyFrames: Long? = null,
    /** Adds a copy below; null hides the action (the empty record track). */
    onDuplicate: (() -> Unit)? = null,
    duplicateEnabled: Boolean = true,
    presets: ChainPresetLibrary? = null
) {
    val audition = rememberEffectAudition(auditionSource)
    var editingName by rememberSaveable { mutableStateOf(false) }
    var normalizeExpanded by rememberSaveable { mutableStateOf(false) }
    var timingExpanded by rememberSaveable { mutableStateOf(false) }
    var confirmDuplicate by rememberSaveable { mutableStateOf(false) }
    var expandedSlot by rememberSaveable { mutableStateOf<Int?>(null) }
    // The empty record track (no audio yet) has no position to adjust.
    val hasAudio = track.fileName.isNotEmpty()
    LaunchedEffect(revision) { audition.stop() }

    // Asked first: the copy appears behind the sheet, so an accidental tap would go unnoticed.
    if (confirmDuplicate && onDuplicate != null) {
        AlertDialog(
            onDismissRequest = { confirmDuplicate = false },
            text = { Text(stringResource(Res.string.track_duplicate_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDuplicate = false
                    onDuplicate()
                    onDismiss()
                }) { Text(stringResource(Res.string.action_duplicate)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDuplicate = false }) { Text(stringResource(Res.string.action_cancel)) }
            }
        )
    }

    EditorSheet(
        onDismiss = onDismiss,
        header = {
            EditorHeader(
                transport = transport,
                audition = audition,
                title = {
                    if (editingName) {
                        key(revision) {
                            NameField(track.name, onName = { name -> onEdit { it.copy(name = name) } },
                                onDone = { editingName = false }, modifier = Modifier.weight(1f))
                        }
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .weight(1f)
                                .clip(MaterialTheme.shapes.small)
                                .clickable(onClickLabel = stringResource(Res.string.track_rename)) { editingName = true }
                                .padding(vertical = 8.dp)
                        ) {
                            Text(track.name, style = MaterialTheme.typography.titleLarge, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            Icon(painterResource(Res.drawable.ic_edit), contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 8.dp).size(18.dp))
                        }
                    }
                }
            ) {
                TrackToggle(
                    checked = track.solo,
                    icon = Res.drawable.ic_solo,
                    description = if (track.solo) Res.string.track_unsolo else Res.string.track_solo,
                    enabled = true,
                    onToggle = onSolo
                )
            }
        }
    ) {
        SectionTitle(Res.string.track_section_input, top = 0.dp)
        track.recordedMetronome?.takeIf { it.enabled }?.let { metronome ->
            CheckRow(
                title = Res.string.effect_remove_metronome,
                checked = track.effects.removeMetronome,
                summary = formatResource(Res.string.effect_remove_metronome_summary, metronome.bpm),
                onChange = { on -> onEdit { it.copy(effects = it.effects.copy(removeMetronome = on)) } }
            )
        }
        if (track.referenceFileName != null) {
            CheckRow(
                title = Res.string.effect_remove_bleed,
                checked = track.effects.removeBleed,
                summary = stringResource(Res.string.effect_remove_bleed_summary),
                onChange = { on -> onEdit { it.copy(effects = it.effects.copy(removeBleed = on)) } }
            )
        }
        // Normalisation stays first: it sets the input level for the effects.
        val normalize = track.effects.normalize
        fun setNormalize(change: (NormalizeEffect) -> NormalizeEffect) =
            onEdit { it.copy(effects = it.effects.copy(normalize = change(it.effects.normalize))) }
        CheckRow(
            title = Res.string.effect_normalize,
            checked = normalize.enabled,
            summary = formatResource(Res.string.value_dbfs, normalize.targetDb),
            expanded = normalizeExpanded,
            onToggleExpanded = { normalizeExpanded = !normalizeExpanded },
            onChange = { on -> setNormalize { it.copy(enabled = on) } }
        )
        if (normalizeExpanded) {
            ValueSlider(
                label = stringResource(Res.string.effect_normalize_target),
                valueText = formatResource(Res.string.value_dbfs, normalize.targetDb),
                value = normalize.targetDb,
                range = NormalizeEffect.MIN_TARGET_DB..NormalizeEffect.MAX_TARGET_DB,
                enabled = normalize.enabled,
                onChange = { db -> setNormalize { it.copy(targetDb = db.roundTo(0.5f)) } }
            )
        }
        if (hasAudio) {
            val latencyMs = framesToMs(track.latency)
            val offsetMs = framesToMs(track.shiftFrames)
            // Folded by default: one line says where the track sits; tracks are never moved by dragging.
            TimingRow(
                summary = if (track.needsLatency) {
                    formatResource(Res.string.track_timing_summary_missing, formatMs(offsetMs))
                } else {
                    formatResource(Res.string.track_timing_summary, formatMs(offsetMs), "$latencyMs ms")
                },
                expanded = timingExpanded,
                onToggle = { timingExpanded = !timingExpanded }
            )
            if (timingExpanded) {
                // An unchanged value keeps its exact frames; edited ones are whole milliseconds.
                fun setLatency(ms: Int) = onEdit { if (framesToMs(it.latency) == ms) it else it.withTiming(latency = msToFrames(ms)) }
                if (track.latencyCalibrated) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                        Text(stringResource(Res.string.track_latency), style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.weight(1f))
                        Text("$latencyMs ms", style = MaterialTheme.typography.labelLarge)
                    }
                } else {
                    MsField(stringResource(Res.string.track_latency), latencyMs, 0..MAX_LATENCY_MS, onChange = ::setLatency)
                    calibratedLatencyFrames?.let { frames ->
                        TextButton(
                            onClick = { setLatency(framesToMs(frames)) },
                            enabled = latencyMs != framesToMs(frames),
                            modifier = Modifier.align(Alignment.End)
                        ) {
                            Text(formatResource(Res.string.track_latency_adopt, "${framesToMs(frames)} ms"))
                        }
                    }
                }
                MsField(stringResource(Res.string.track_offset), offsetMs, -MAX_OFFSET_MS..MAX_OFFSET_MS, signed = true) { ms ->
                    onEdit { if (framesToMs(it.shiftFrames) == ms) it else it.withTiming(shift = msToFrames(ms)) }
                }
            }
        }

        SectionTitle(Res.string.track_effects)
        key(revision) {
            EffectChainEditor(
                chain = track.effects.chain,
                onChange = { chain -> onEdit { it.copy(effects = it.effects.copy(chain = chain)) } },
                library = library,
                audition = audition,
                auditionSource = auditionSource,
                live = true,
                presets = presets,
                expandedSlot = expandedSlot,
                onExpandedSlot = { expandedSlot = it }
            )
        }

        SectionTitle(Res.string.track_section_channel)
        VolumeSlider(track.volume) { gain -> onEdit { it.copy(volume = gain) } }
        ValueSlider(
            label = stringResource(if (track.channels == 2) Res.string.track_balance else Res.string.track_pan),
            valueText = panText(track.pan),
            value = track.pan,
            range = -1f..1f,
            // Snap to the centre so it is easy to hit again.
            onChange = { pan -> onEdit { it.copy(pan = if (abs(pan) < 0.06f) 0f else pan.roundTo(0.01f)) } }
        )
        if (onDuplicate != null) {
            TextButton(onClick = { confirmDuplicate = true }, enabled = duplicateEnabled,
                modifier = Modifier.padding(top = 8.dp).align(Alignment.CenterHorizontally)) {
                Icon(painterResource(Res.drawable.ic_copy), contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                Text(stringResource(Res.string.track_duplicate))
            }
        }
    }
}

/** Renames while typing; an empty field keeps the last name. */
@Composable
private fun NameField(name: String, onName: (String) -> Unit, onDone: () -> Unit, modifier: Modifier) {
    var text by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(name, TextRange(name.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            if (it.text.isNotBlank()) onName(it.text.trim())
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = modifier.focusRequester(focus)
    )
}

/** Effect chain on the whole mix, followed by the fixed loudness and limiter stage and the playback volume. */
@Composable
fun MasterEditor(
    chain: List<EffectSlot>,
    volume: Float,
    onChain: (List<EffectSlot>) -> Unit,
    onVolume: (Float) -> Unit,
    onDismiss: () -> Unit,
    transport: EditorTransport,
    library: EffectLibrary,
    revision: Int = 0,
    auditionSource: AuditionSource = SampleAuditionSource,
    presets: ChainPresetLibrary? = null
) {
    val audition = rememberEffectAudition(auditionSource)
    var expandedSlot by rememberSaveable { mutableStateOf<Int?>(null) }
    LaunchedEffect(revision) { audition.stop() }
    EditorSheet(
        onDismiss = onDismiss,
        header = { EditorHeader(transport, audition, title = { SheetTitle(stringResource(Res.string.master_title)) }) }
    ) {
        key(revision) {
            EffectChainEditor(chain, onChange = onChain, library = library, audition = audition, auditionSource = auditionSource,
                presets = presets, expandedSlot = expandedSlot, onExpandedSlot = { expandedSlot = it })
        }
        VolumeSlider(volume, onVolume)
    }
}

internal fun reverbPresetName(preset: ReverbEffect.Preset) = when (preset) {
    ReverbEffect.Preset.Chamber -> Res.string.reverb_preset_chamber
    ReverbEffect.Preset.Room -> Res.string.reverb_preset_room
    ReverbEffect.Preset.Hall -> Res.string.reverb_preset_hall
    ReverbEffect.Preset.Church -> Res.string.reverb_preset_church
    ReverbEffect.Preset.Cathedral -> Res.string.reverb_preset_cathedral
}

internal fun tonePresetName(preset: TonePreset) = when (preset) {
    TonePreset.Vocals -> Res.string.tone_preset_vocals
    TonePreset.Guitar -> Res.string.tone_preset_guitar
    TonePreset.Piano -> Res.string.tone_preset_piano
    TonePreset.Neutral -> Res.string.tone_preset_neutral
}

/** Preset selection as a drop-down; shows [customName] once the values no longer match a preset. */
@Composable
internal fun <T> PresetDropdown(
    label: String,
    selected: T?,
    presets: List<T>,
    name: (T) -> StringResource,
    enabled: Boolean,
    onSelect: (T) -> Unit,
    customName: StringResource = Res.string.reverb_preset_custom,
    detail: @Composable (T) -> String? = { null }
) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            modifier = Modifier.weight(1f)
        )
        Box {
            OutlinedButton(onClick = { expanded = true }, enabled = enabled) {
                Text(stringResource(selected?.let(name) ?: customName))
                Icon(painterResource(Res.drawable.ic_arrow_drop_down), contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                presets.forEach { preset ->
                    DropdownMenuItem(
                        text = { Text(stringResource(name(preset))) },
                        trailingIcon = detail(preset)?.let { text ->
                            {
                                Text(
                                    text,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        onClick = {
                            onSelect(preset)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
internal fun SectionTitle(title: StringResource, top: Dp = 12.dp) {
    Text(
        stringResource(title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = top, bottom = 4.dp)
    )
}

/**
 * On/off row with the check box on the right, like the effect rows. With [onToggleExpanded], a tap on
 * the text folds out the controls below.
 */
@Composable
internal fun CheckRow(
    title: StringResource,
    checked: Boolean,
    summary: String? = null,
    expanded: Boolean? = null,
    onToggleExpanded: (() -> Unit)? = null,
    onChange: (Boolean) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .weight(1f)
                .then(if (onToggleExpanded != null) Modifier.clickable(onClick = onToggleExpanded) else Modifier)
                .padding(vertical = 8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(title), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                summary?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (expanded != null) {
                Icon(
                    painterResource(Res.drawable.ic_arrow_drop_down),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.rotate(if (expanded) 180f else 0f)
                )
            }
        }
        Checkbox(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
internal fun ValueSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    enabled: Boolean = true
) {
    val color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = color, modifier = Modifier.weight(1f))
            Text(valueText, style = MaterialTheme.typography.labelLarge, color = color)
        }
        Slider(
            value = value.coerceIn(range),
            onValueChange = onChange,
            valueRange = range,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/** Track or master volume: a slider in dB from −∞ to +6 dB over a stored linear [gain]. */
@Composable
internal fun VolumeSlider(gain: Float, onChange: (Float) -> Unit) = ValueSlider(
    label = stringResource(Res.string.track_volume),
    valueText = formatGainDb(gain),
    value = VolumeScale.position(gain),
    range = VolumeScale.range,
    onChange = { onChange(VolumeScale.gain(it)) }
)

private const val MAX_LATENCY_MS = 1_000
private const val MAX_OFFSET_MS = 10_000

private fun framesToMs(frames: Long) = Math.round(frames * 1000.0 / NativeAudio.SAMPLE_RATE).toInt()

private fun msToFrames(ms: Int) = ms.toLong() * NativeAudio.SAMPLE_RATE / 1000

/** "+12 ms", "−8 ms", "0 ms". */
private fun formatMs(ms: Int) = when {
    ms > 0 -> "+$ms ms"
    ms < 0 -> "−${-ms} ms"
    else -> "0 ms"
}

/** The folded timing line of the input section: a tap shows latency and offset. */
@Composable
private fun TimingRow(summary: String, expanded: Boolean, onToggle: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(vertical = 8.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(Res.string.track_timing), style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(
            painterResource(Res.drawable.ic_arrow_drop_down),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp).rotate(if (expanded) 180f else 0f)
        )
    }
}

/**
 * Milliseconds as − / field / +: the buttons nudge by 1 ms, the field takes a typed value. Values outside [range]
 * are clamped; an unfinished entry such as "-" keeps the last valid value.
 */
@Composable
private fun MsField(label: String, value: Int, range: IntRange, signed: Boolean = false, onChange: (Int) -> Unit) {
    var text by remember { mutableStateOf(value.toString()) }
    // Follows changes from the buttons or "adopt" (and clamping), without disturbing what is being typed.
    LaunchedEffect(value) { if (text.toIntOrNull() != value) text = value.toString() }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
        TextButton(onClick = { onChange((value - 1).coerceIn(range)) }, enabled = value > range.first) { Text("−") }
        OutlinedTextField(
            value = text,
            onValueChange = { typed ->
                val clean = typed.filterIndexed { index, c -> c.isDigit() || (signed && c == '-' && index == 0) }.take(6)
                text = clean
                clean.toIntOrNull()?.let { onChange(it.coerceIn(range)) }
            },
            singleLine = true,
            suffix = { Text("ms") },
            textStyle = MaterialTheme.typography.bodyLarge.copy(textAlign = TextAlign.End),
            keyboardOptions = KeyboardOptions(keyboardType = if (signed) KeyboardType.Text else KeyboardType.Number,
                imeAction = ImeAction.Done),
            modifier = Modifier.width(120.dp)
        )
        TextButton(onClick = { onChange((value + 1).coerceIn(range)) }, enabled = value < range.last) { Text("+") }
    }
}
