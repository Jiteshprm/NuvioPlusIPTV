@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.nuvio.tv.livetv.mui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.record.LiveTvNotice
import com.nuvio.tv.livetv.record.PickedTimes
import com.nuvio.tv.livetv.record.RecordingChange
import com.nuvio.tv.livetv.record.RepeatRule
import com.nuvio.tv.livetv.record.TimesRequest
import com.nuvio.tv.livetv.record.rememberPickedTimes
import com.nuvio.tv.livetv.ui.LiveTvViewModel
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R

private val REPEAT_NAMES = listOf(
    R.string.iptv_manual_recording_repeat_never,
    R.string.iptv_manual_recording_repeat_every_day,
    R.string.iptv_manual_recording_repeat_weekdays,
    R.string.iptv_manual_recording_repeat_weekends,
    R.string.iptv_manual_recording_repeat_custom,
)
/** Calendar day numbers (Sunday = 1) in the order they are shown, Monday first. */
private val WEEK = listOf(2, 3, 4, 5, 6, 7, 1)

/** Which channel it's for: only to read, so it has no arrows and the highlight doesn't stop on it. */
@Composable
private fun ChannelRow(name: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        MuiText(stringResource(R.string.iptv_manual_recording_channel), size = 17, color = Mui.Dim, weight = FontWeight.SemiBold, modifier = Modifier.width(150.dp))
        MuiText(name, size = 19, weight = FontWeight.Bold, modifier = Modifier.weight(1f), align = TextAlign.Center)
    }
}

/**
 * One setting: its name on the left; the value between two arrows on the right. Left / Right change it, OK steps forward.
 * Without [steps] there is nothing to step through: no arrows, and only OK does something.
 */
@Composable
private fun StepRow(label: String, value: String, requester: FocusRequester? = null, down: FocusRequester? = null, steps: Boolean = true, onStep: (Int) -> Unit) {
    // Arabic and Hebrew mirror the row, so the keys swap with its arrows.
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val back = if (rtl) Key.DirectionRight else Key.DirectionLeft
    val forward = if (rtl) Key.DirectionLeft else Key.DirectionRight
    MuiFocusBox(
        Modifier.then(if (down != null) Modifier.focusProperties { this.down = down } else Modifier).fillMaxWidth().onKeyEvent { e ->
            if (!steps || e.type != KeyEventType.KeyDown) return@onKeyEvent false
            when (e.key) {
                back -> { onStep(-1); true }
                forward -> { onStep(1); true }
                else -> false
            }
        },
        shape = RoundedCornerShape(14.dp), scale = 1f, ring = false, requester = requester, fill = Mui.Focus,
        onClick = { onStep(1) },
    ) { _ ->
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Mui.Raised.copy(alpha = 0.6f)).padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MuiText(label, size = 17, color = Mui.Dim, weight = FontWeight.SemiBold, modifier = Modifier.width(150.dp))
            if (steps) Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, null, tint = Mui.Dim)
            MuiText(value, size = 19, weight = FontWeight.Bold, modifier = Modifier.weight(1f), align = TextAlign.Center)
            if (steps) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Mui.Dim)
        }
    }
}

/**
 * "Schedule a recording": record [channel] at a time you choose, once or on repeat. It makes the recording with the
 * same call the classic dialog uses (`scheduler.addManual`), so repeats, Start Early / Keep Recording After and the
 * Recordings list all behave as before.
 */
@Composable
internal fun MuiScheduleRecording(vm: LiveTvViewModel, channel: LiveChannel, onClose: () -> Unit) = MuiScheduleRecording(
    channelName = channel.name,
    // The app's own 12 / 24-hour setting, as everywhere in Live TV.
    use24h = remember { vm.settings.value.use24HourClock },
    onSchedule = { name, start, stop, days -> LiveTvNotice.show(vm.scheduler.addManual(channel, name, start, stop, days)) },
    onKeyword = { term -> vm.scheduler.addKeyword(channel, term) },
    onClose = onClose,
)

/**
 * The same screen to change a recording that's already set: it opens on that recording's own name and times,
 * and has no Keyword Recording. Also for a show from the guide before it's set. In a window of its own, as Recordings' other pop-ups are, so the list behind keeps its highlight.
 */
@Composable
internal fun MuiChangeRecording(
    channelName: String,
    use24h: Boolean,
    change: RecordingChange,
    onSave: (String, Long, Long, Set<Int>) -> Unit,
    onClose: () -> Unit,
) = androidx.compose.ui.window.Dialog(
    onDismissRequest = onClose,
    properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
) {
    // Nothing in this window opened it: closing it must not move the highlight in the page behind.
    remember { MuiFocusMemory.last = null; MuiFocusMemory.handoff = null }
    // A new window starts from the screen's own density.
    androidx.compose.runtime.CompositionLocalProvider(LocalMuiScaled provides false) {
        MuiScheduleRecording(channelName, use24h, onSave, onKeyword = null, onClose = onClose, change = change)
    }
}

@Composable
internal fun MuiScheduleRecording(
    channelName: String,
    use24h: Boolean,
    onSchedule: (name: String, startMs: Long, stopMs: Long, days: Set<Int>) -> Unit,
    onKeyword: (suspend (String) -> com.nuvio.tv.livetv.record.KeywordRecordingResult)?,
    onClose: () -> Unit,
    change: RecordingChange? = null,
) {
    val now = remember { System.currentTimeMillis() }
    val startCal = remember {
        Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            add(Calendar.MINUTE, 15 - get(Calendar.MINUTE) % 15)
        }
    }
    val firstDay = remember { change?.dayOffset(now) ?: 0 }
    var dayOffset by remember { mutableIntStateOf(firstDay) }
    var minuteOfDay by remember { mutableIntStateOf(change?.minuteOfDay ?: startCal.get(Calendar.HOUR_OF_DAY) * 60 + startCal.get(Calendar.MINUTE)) }
    if (change == null) LaunchedEffect(Unit) {
        // The next quarter hour can already be after midnight.
        val today = Calendar.getInstance().apply { timeInMillis = now }
        if (startCal.get(Calendar.DAY_OF_YEAR) != today.get(Calendar.DAY_OF_YEAR)) dayOffset = 1
    }
    var lengthMin by remember { mutableIntStateOf(change?.lengthMin ?: 120) }
    var repeat by remember { mutableIntStateOf(change?.repeatChoice ?: 0) }
    var customDays by remember { mutableStateOf(change?.days.orEmpty()) }
    var customName by remember { mutableStateOf(change?.title) }
    var naming by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    // Keyword Recording (as the classic dialog): a word or phrase in this channel's programme titles.
    var keywording by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val pickDayError = stringResource(R.string.iptv_manual_recording_pick_day_error)
    val timePassedError = stringResource(R.string.iptv_manual_recording_time_passed_error)

    fun repeatDays(): Set<Int> = when (REPEAT_NAMES[repeat]) {
        R.string.iptv_manual_recording_repeat_every_day -> (1..7).toSet()
        R.string.iptv_manual_recording_repeat_weekdays -> setOf(2, 3, 4, 5, 6)
        R.string.iptv_manual_recording_repeat_weekends -> setOf(1, 7)
        R.string.iptv_manual_recording_repeat_custom -> customDays
        else -> emptySet()
    }
    fun startMs(): Long = recordingStartMs(now, dayOffset, minuteOfDay)
    fun nextAiring(days: Set<Int>): Long {
        for (ahead in 0..7) {
            val c = Calendar.getInstance().apply {
                timeInMillis = now
                add(Calendar.DAY_OF_YEAR, ahead)
                set(Calendar.HOUR_OF_DAY, minuteOfDay / 60); set(Calendar.MINUTE, minuteOfDay % 60)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            if (c.get(Calendar.DAY_OF_WEEK) in days && c.timeInMillis > now) return c.timeInMillis
        }
        return now
    }

    val timeFmt = remember(use24h) { SimpleDateFormat(if (use24h) "HH:mm" else "h:mm a", Locale.getDefault()) }
    val dayFmt = remember { SimpleDateFormat("EEE d MMM", Locale.getDefault()) }
    val shortDays = remember { java.text.DateFormatSymbols.getInstance().shortWeekdays }
    val defaultName = if (repeat == 0) stringResource(R.string.iptv_manual_recording_default_name_day, channelName, SimpleDateFormat("EEE", Locale.getDefault()).format(Date(startMs())), timeFmt.format(Date(startMs())))
        else stringResource(R.string.iptv_manual_recording_default_name, channelName, timeFmt.format(Date(startMs())))
    val name = customName?.takeIf { it.isNotBlank() } ?: defaultName

    if (naming) {
        MuiNameDialog(
            title = stringResource(R.string.iptv_manual_recording_name_title), initial = name, confirmLabel = stringResource(R.string.iptv_manual_recording_set),
            onDone = { customName = it.trim().ifBlank { null }; naming = false },
            onClose = { naming = false },
        )
        return
    }
    if (keywording && onKeyword != null) {
        val added = stringResource(R.string.iptv_keyword_recording_dialog_added)
        val duplicate = stringResource(R.string.iptv_keyword_recording_dialog_duplicate)
        val invalid = stringResource(R.string.iptv_keyword_recording_dialog_invalid)
        val failed = stringResource(R.string.iptv_keyword_recording_dialog_save_failed)
        MuiNameDialog(
            title = stringResource(R.string.iptv_keyword_recording_dialog_title),
            initial = "",
            confirmLabel = stringResource(R.string.action_save),
            hint = stringResource(R.string.iptv_keyword_recording_dialog_description),
            placeholder = stringResource(R.string.iptv_keyword_recording_dialog_hint),
            onDone = { text ->
                val term = text.trim()
                if (term.isEmpty()) LiveTvNotice.show(invalid)
                else scope.launch {
                    val message = try {
                        when (onKeyword(term)) {
                            com.nuvio.tv.livetv.record.KeywordRecordingResult.ADDED -> { LiveTvNotice.show(added); keywording = false; onClose(); return@launch }
                            com.nuvio.tv.livetv.record.KeywordRecordingResult.ALREADY_EXISTS -> duplicate
                            com.nuvio.tv.livetv.record.KeywordRecordingResult.INVALID -> invalid
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { failed }
                    LiveTvNotice.show(message)
                }
            },
            onClose = { keywording = false },
        )
        return
    }

    val first = remember { FocusRequester() }
    val save = remember { FocusRequester() }
    LaunchedEffect(Unit) { muiTakeFocus(first) }
    MuiDialogFrame(title = stringResource(if (change?.isNew == false) R.string.iptv_change_recording else R.string.iptv_manual_recording_title), subtitle = stringResource(R.string.iptv_manual_recording_hint), onClose = onClose, width = 620.dp) {
        Column3(Modifier) {
            ChannelRow(channelName)
            val custom = REPEAT_NAMES[repeat] == R.string.iptv_manual_recording_repeat_custom
            val canRepeat = change?.canRepeat != false
            if (canRepeat) StepRow(
                stringResource(R.string.iptv_manual_recording_repeat),
                if (custom && customDays.isNotEmpty()) RepeatRule.daysLabel(androidx.compose.ui.platform.LocalContext.current, customDays)
                else if (custom) stringResource(R.string.iptv_manual_recording_pick_days) else stringResource(REPEAT_NAMES[repeat]),
                requester = first,
            ) { d ->
                repeat = (repeat + d + REPEAT_NAMES.size) % REPEAT_NAMES.size; problem = null
            }
            if (custom) {
                Row(Modifier.padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WEEK.forEach { d ->
                        MuiPill(shortDays[d].take(3), selected = d in customDays, height = 40.dp, onClick = {
                            customDays = if (d in customDays) customDays - d else customDays + d; problem = null
                        })
                    }
                }
            }
            if (repeat == 0) {
                StepRow(stringResource(R.string.iptv_manual_recording_day), when (dayOffset) {
                    0 -> stringResource(R.string.iptv_manual_recording_today)
                    1 -> stringResource(R.string.iptv_manual_recording_tomorrow)
                    else -> dayFmt.format(Date(startMs()))
                }, requester = first.takeIf { !canRepeat }) { d ->
                    dayOffset = (dayOffset + d).coerceIn(minOf(0, firstDay), maxOf(30, firstDay)); problem = null
                }
            }
            StepRow(stringResource(R.string.iptv_manual_recording_start_time), timeFmt.format(Date(startMs()))) { d ->
                minuteOfDay = Math.floorMod(if (change != null) RecordingChange.step(minuteOfDay, d) else minuteOfDay + d * 15, 1440); problem = null
            }
            StepRow(stringResource(R.string.iptv_manual_recording_length), when {
                lengthMin < 60 -> stringResource(R.string.iptv_manual_recording_length_min, lengthMin)
                lengthMin % 60 == 0 -> stringResource(R.string.iptv_manual_recording_length_h, lengthMin / 60)
                else -> stringResource(R.string.iptv_manual_recording_length_h_min, lengthMin / 60, lengthMin % 60)
            }) { d ->
                lengthMin = if (change != null) RecordingChange.step(lengthMin, d).coerceIn(RecordingChange.MIN_LENGTH_MIN, maxOf(RecordingChange.MAX_LENGTH_MIN, change.lengthMin))
                    else (lengthMin + d * 30).coerceIn(30, 8 * 60)
            }
            // Down goes to Save: the nearest button by position is Cancel, which would lose the changes.
            StepRow(stringResource(R.string.iptv_manual_recording_name), name, down = save.takeIf { change != null }, steps = false) { naming = true }
        }
        Spacer(Modifier.height(8.dp))
        MuiText(
            stringResource(
                if (repeat != 0) R.string.iptv_manual_recording_ends_at_weekly else R.string.iptv_manual_recording_ends_at,
                timeFmt.format(Date(startMs() + lengthMin * 60_000L))
            ),
            size = 13, color = Mui.Dim, maxLines = 3,
        )
        problem?.let { MuiText(it, size = 14, color = Mui.Live, modifier = Modifier.padding(top = 4.dp), maxLines = 2) }
        Spacer(Modifier.height(16.dp))
        MuiDialogButtons {
            MuiPill(stringResource(if (change?.isNew == false) R.string.action_save else R.string.iptv_manual_recording_schedule), selected = true, requester = save, vector = Icons.Filled.FiberManualRecord, onClick = {
                val days = repeatDays()
                if (repeat != 0) {
                    if (days.isEmpty()) problem = pickDayError
                    else {
                        val start = nextAiring(days)
                        onSchedule(name, start, start + lengthMin * 60_000L, days)
                        onClose()
                    }
                } else {
                    val (start, stop) = change?.times(startMs(), lengthMin) ?: startMs().let { it to it + lengthMin * 60_000L }
                    if (stop <= System.currentTimeMillis()) problem = timePassedError
                    else {
                        onSchedule(name, start, stop, emptySet())
                        onClose()
                    }
                }
            })
            if (onKeyword != null) MuiPill(stringResource(R.string.iptv_keyword_recording_dialog_title), selected = false, onClick = { keywording = true })
            MuiPill(stringResource(R.string.action_cancel), selected = false, onClick = onClose)
        }
    }
}

/** [minuteOfDay] on the day [dayOffset] days from [now], by the calendar: a day is not 24 hours when the clocks change. */
internal fun recordingStartMs(now: Long, dayOffset: Int, minuteOfDay: Int): Long = Calendar.getInstance().apply {
    timeInMillis = now
    add(Calendar.DAY_OF_YEAR, dayOffset)
    set(Calendar.HOUR_OF_DAY, minuteOfDay / 60); set(Calendar.MINUTE, minuteOfDay % 60)
    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

/** A column of rows with a small gap. */
@Composable
private fun Column3(modifier: Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    androidx.compose.foundation.layout.Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
}

/**
 * A start and an end for [request]: a show's own times to begin with, changed in steps of five minutes. The
 * highlight begins on the button, so a guide that's right needs only one more OK.
 */
@Composable
internal fun MuiPickTimes(
    request: TimesRequest,
    use24h: Boolean,
    onDone: (TimesRequest, PickedTimes) -> Unit,
    onClose: () -> Unit,
) = androidx.compose.ui.window.Dialog(
    onDismissRequest = onClose,
    properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
) {
    remember { MuiFocusMemory.last = null; MuiFocusMemory.handoff = null }
    androidx.compose.runtime.CompositionLocalProvider(LocalMuiScaled provides false) {
        val state = rememberPickedTimes(request, use24h)
        if (state.naming) {
            MuiNameDialog(
                title = stringResource(R.string.iptv_manual_recording_name_title), initial = state.name, confirmLabel = stringResource(R.string.iptv_manual_recording_set),
                onDone = { state.rename(it); state.naming = false },
                onClose = { state.naming = false },
            )
            return@CompositionLocalProvider
        }
        val go = remember { FocusRequester() }
        LaunchedEffect(Unit) { muiTakeFocus(go) }
        MuiDialogFrame(title = com.nuvio.tv.livetv.ui.timesTitle(request.kind), subtitle = stringResource(R.string.iptv_times_hint), onClose = onClose, width = 620.dp) {
            val now = request.kind == TimesRequest.Kind.NOW
            val play = request.kind == TimesRequest.Kind.PLAY_BETWEEN
            Column3(Modifier) {
                ChannelRow(request.channel.name)
                if (!now) StepRow(stringResource(R.string.iptv_manual_recording_day), state.day) { state.range = state.range.stepDay(it) }
                if (!now) StepRow(stringResource(R.string.iptv_manual_recording_start_time), state.start) { state.range = state.range.stepStart(it) }
                else StepRow(stringResource(R.string.iptv_manual_recording_start_time), stringResource(R.string.iptv_times_now), steps = false) { }
                StepRow(stringResource(R.string.iptv_times_end_time), state.stop, down = go.takeIf { play }) { state.range = state.range.stepStop(it) }
                if (!play) StepRow(stringResource(R.string.iptv_manual_recording_name), state.name, down = go, steps = false) { state.naming = true }
            }
            Spacer(Modifier.height(8.dp))
            MuiText(com.nuvio.tv.livetv.ui.timesNote(request.kind, state.range.stopMs - state.range.startMs), size = 13, color = Mui.Dim, maxLines = 3)
            Spacer(Modifier.height(16.dp))
            MuiDialogButtons {
                MuiPill(com.nuvio.tv.livetv.ui.timesConfirm(request.kind), selected = true, requester = go,
                    vector = if (play) Icons.Filled.PlayArrow else Icons.Filled.FiberManualRecord, onClick = { onDone(request, state.picked()) })
                MuiPill(stringResource(R.string.action_cancel), selected = false, onClick = onClose)
            }
        }
    }
}
