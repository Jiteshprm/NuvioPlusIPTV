package com.nuvio.tv.livetv.record

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.tv.R
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.ui.LiveDialog
import com.nuvio.tv.livetv.ui.LiveFocusRow
import com.nuvio.tv.livetv.ui.LiveSteppedValue
import com.nuvio.tv.livetv.ui.LiveText
import com.nuvio.tv.livetv.ui.LiveTextField
import com.nuvio.tv.livetv.ui.MenuItem
import com.nuvio.tv.livetv.ui.TextInputDialog
import com.nuvio.tv.livetv.ui.focusedTextColor
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * "Schedule a Recording": a channel, a day, a start time and a length, for channels with no
 * listings (PPV events, a game that isn't in the guide). ◀ ▶ change the highlighted value.
 * Repeat records the same time every week on the days picked ([onSchedule]'s days, as
 * Calendar.SUNDAY..SATURDAY; empty: just once).
 * [onKeyword] saves a programme title rule for the same channel (null: not offered).
 * [change]: a recording that's already set, to change its name and times instead of setting a new one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ManualRecordingDialog(
    channel: LiveChannel,
    use24h: Boolean,
    onSchedule: (title: String, startMs: Long, stopMs: Long, days: Set<Int>) -> Unit,
    onKeyword: (suspend (String) -> KeywordRecordingResult)?,
    onDismiss: () -> Unit,
    change: RecordingChange? = null,
) {
    val now = remember { System.currentTimeMillis() }
    // Start: the next quarter hour, today.
    val startCal = remember {
        Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            val m = get(Calendar.MINUTE)
            add(Calendar.MINUTE, 15 - m % 15)
        }
    }
    val firstDay = remember { change?.dayOffset(now) ?: 0 }
    var dayOffset by remember { mutableIntStateOf(firstDay) }
    var minuteOfDay by remember {
        mutableIntStateOf(change?.minuteOfDay ?: startCal.get(Calendar.HOUR_OF_DAY) * 60 + startCal.get(Calendar.MINUTE))
    }
    // The next quarter hour can be after midnight.
    if (change == null) LaunchedEffect(Unit) {
        val today = Calendar.getInstance().apply { timeInMillis = now }
        if (startCal.get(Calendar.DAY_OF_YEAR) != today.get(Calendar.DAY_OF_YEAR)) dayOffset = 1
    }
    var lengthMin by remember { mutableIntStateOf(change?.lengthMin ?: 120) }
    var customName by remember { mutableStateOf(change?.title) }
    var editing by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val pickDayError = stringResource(R.string.iptv_manual_recording_pick_day_error)
    val timePassedError = stringResource(R.string.iptv_manual_recording_time_passed_error)
    val badTimeError = stringResource(R.string.iptv_manual_recording_bad_time_error)
    // Repeat: one of the presets, or days picked one by one (Custom).
    var repeat by remember { mutableIntStateOf(change?.repeatChoice ?: 0) }
    var customDays by remember { mutableStateOf(change?.days.orEmpty()) }
    var pickingDays by remember { mutableStateOf(false) }
    fun repeatDays(): Set<Int> = when (REPEATS[repeat]) {
        R.string.iptv_manual_recording_repeat_every_day -> (1..7).toSet()
        R.string.iptv_manual_recording_repeat_weekdays -> setOf(2, 3, 4, 5, 6)
        R.string.iptv_manual_recording_repeat_weekends -> setOf(1, 7)
        R.string.iptv_manual_recording_repeat_custom -> customDays
        else -> emptySet()
    }
    @Composable
    fun repeatLabel(): String = when (REPEATS[repeat]) {
        R.string.iptv_manual_recording_repeat_custom ->
            if (customDays.isEmpty()) stringResource(R.string.iptv_manual_recording_pick_days)
            else RepeatRule.daysLabel(androidx.compose.ui.platform.LocalContext.current, customDays)
        else -> stringResource(REPEATS[repeat])
    }

    fun startMs(): Long = Calendar.getInstance().apply {
        timeInMillis = now
        add(Calendar.DAY_OF_YEAR, dayOffset)
        set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
        set(Calendar.MINUTE, minuteOfDay % 60)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    val timeFmt = remember(use24h) { SimpleDateFormat(if (use24h) "HH:mm" else "h:mm a", Locale.getDefault()) }
    val dayFmt = remember { SimpleDateFormat("EEE d MMM", Locale.getDefault()) }
    @Composable
    fun dayLabel(offset: Int): String = when (offset) {
        0 -> stringResource(R.string.iptv_manual_recording_today)
        1 -> stringResource(R.string.iptv_manual_recording_tomorrow)
        else -> dayFmt.format(Date(now + offset * 86_400_000L))
    }
    @Composable
    fun lengthLabel(m: Int): String = when {
        m < 60 -> stringResource(R.string.iptv_manual_recording_length_min, m)
        m % 60 == 0 -> stringResource(R.string.iptv_manual_recording_length_h, m / 60)
        else -> stringResource(R.string.iptv_manual_recording_length_h_min, m / 60, m % 60)
    }
    val defaultName = if (repeat == 0) stringResource(
            R.string.iptv_manual_recording_default_name_day, channel.name,
            SimpleDateFormat("EEE", Locale.getDefault()).format(Date(startMs())), timeFmt.format(Date(startMs()))
        ) else stringResource(R.string.iptv_manual_recording_default_name, channel.name, timeFmt.format(Date(startMs())))
    val name = customName?.takeIf { it.isNotBlank() } ?: defaultName

    val first = remember { FocusRequester() }
    val keywordButton = remember { FocusRequester() }
    val save = remember { FocusRequester() }
    var enteringKeyword by remember { mutableStateOf(false) }
    var restoreKeywordFocus by remember { mutableStateOf(false) }
    if (enteringKeyword && onKeyword != null) {
        KeywordRecordingDialog(
            channelName = channel.name,
            onKeyword = onKeyword,
            onAdded = onDismiss,
            onDismiss = {
                enteringKeyword = false
                restoreKeywordFocus = true
            }
        )
        return
    }

    LiveDialog(onDismiss = onDismiss, width = 520.dp) {
        // At the larger interface sizes the form is taller than the screen: the settings scroll, and
        // the buttons stay in view under them.
        Column {
            LiveText(stringResource(if (change?.isNew == false) R.string.iptv_change_recording else R.string.iptv_manual_recording_title), size = 20.sp, weight = FontWeight.Bold)
            LiveText(stringResource(R.string.iptv_manual_recording_hint), color = NuvioTheme.colors.TextSecondary, size = 13.sp)
            Spacer(Modifier.height(12.dp))
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(2.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ChannelRow(if (channel.number > 0) stringResource(R.string.iptv_manual_recording_channel_label, channel.number, channel.name) else channel.name)
                    if (change?.canRepeat != false) ValueRow(
                        stringResource(R.string.iptv_manual_recording_repeat), repeatLabel(),
                        modifier = if (repeat != 0) Modifier.focusRequester(first) else Modifier,
                        onChange = { d -> repeat = Math.floorMod(repeat + d, REPEATS.size); problem = null },
                        onClick = {
                            if (REPEATS[repeat] == R.string.iptv_manual_recording_repeat_custom) pickingDays = true
                            else { repeat = (repeat + 1) % REPEATS.size; problem = null }
                        }
                    )
                    // Repeating: it starts on the next day picked, so there's no day to choose.
                    if (repeat == 0) ValueRow(
                        stringResource(R.string.iptv_manual_recording_day), dayLabel(dayOffset),
                        modifier = Modifier.focusRequester(first),
                        onChange = { d -> dayOffset = (dayOffset + d).coerceIn(minOf(0, firstDay), maxOf(7, firstDay)); problem = null },
                        onClick = { dayOffset = if (dayOffset >= maxOf(7, firstDay)) 0 else dayOffset + 1; problem = null }
                    )
                    ValueRow(
                        stringResource(R.string.iptv_manual_recording_start_time), timeFmt.format(Date(startMs())),
                        onChange = { d -> minuteOfDay = Math.floorMod(if (change != null) RecordingChange.step(minuteOfDay, d) else minuteOfDay + d * 5, 24 * 60); problem = null },
                        onClick = { editing = "time" }
                    )
                    ValueRow(
                        stringResource(R.string.iptv_manual_recording_length), lengthLabel(lengthMin),
                        onChange = { d ->
                            lengthMin = if (change != null) RecordingChange.step(lengthMin, d).coerceIn(RecordingChange.MIN_LENGTH_MIN, maxOf(RecordingChange.MAX_LENGTH_MIN, change.lengthMin))
                                else (lengthMin + d * 30).coerceIn(30, 8 * 60)
                            problem = null
                        },
                        onClick = { lengthMin = if (lengthMin >= 8 * 60) 30 else lengthMin + 30; problem = null }
                    )
                    // Down goes to Save: the nearest button by position is Cancel, which would lose the changes.
                    ValueRow(stringResource(R.string.iptv_manual_recording_name), name,
                        modifier = if (change != null) Modifier.focusProperties { down = save } else Modifier, onChange = null, onClick = { editing = "name" })
                }
                Spacer(Modifier.height(6.dp))
                LiveText(
                    if (repeat != 0) stringResource(
                        R.string.iptv_manual_recording_ends_at_weekly, timeFmt.format(Date(startMs() + lengthMin * 60_000L))
                    ) else stringResource(
                        R.string.iptv_manual_recording_ends_at, timeFmt.format(Date(startMs() + lengthMin * 60_000L))
                    ),
                    color = NuvioTheme.colors.TextSecondary, size = 13.sp, maxLines = 3
                )
                problem?.let {
                    Spacer(Modifier.height(4.dp))
                    LiveText(it, color = NuvioTheme.colors.Error, size = 13.sp, maxLines = 2)
                }
            }
            Spacer(Modifier.height(12.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LiveFocusRow(modifier = Modifier.focusRequester(save), onClick = {
                    val days = repeatDays()
                    if (repeat != 0) {
                        if (days.isEmpty()) problem = pickDayError
                        else {
                            // The first airing: today's time if it's still to come, else the next day picked.
                            val start = nextAiring(System.currentTimeMillis(), minuteOfDay, days)
                            onSchedule(name, start, start + lengthMin * 60_000L, days)
                        }
                    } else {
                        val (start, stop) = change?.times(startMs(), lengthMin) ?: startMs().let { it to it + lengthMin * 60_000L }
                        if (stop <= System.currentTimeMillis()) {
                            problem = timePassedError
                        } else onSchedule(name, start, stop, emptySet())
                    }
                }) { f -> LiveText(stringResource(if (change?.isNew == false) R.string.action_save else R.string.iptv_manual_recording_schedule), color = focusedTextColor(f)) }
                LiveFocusRow(onClick = onDismiss) { f -> LiveText(stringResource(R.string.action_cancel), color = focusedTextColor(f)) }
                if (onKeyword != null) LiveFocusRow(modifier = Modifier.focusRequester(keywordButton), onClick = { enteringKeyword = true }) { focused ->
                    LiveText(stringResource(R.string.iptv_keyword_recording_dialog_title), color = focusedTextColor(focused))
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        delay(60)
        runCatching { (if (restoreKeywordFocus) keywordButton else first).requestFocus() }
    }

    if (pickingDays) RepeatDaysPicker(
        selected = customDays,
        onToggle = { d -> customDays = if (d in customDays) customDays - d else customDays + d; problem = null },
        onDone = { pickingDays = false }
    )

    when (editing) {
        "time" -> TextInputDialog(
            title = stringResource(R.string.iptv_manual_recording_start_time),
            initial = timeFmt.format(Date(startMs())),
            hint = if (use24h) stringResource(R.string.iptv_manual_recording_time_hint_24h)
                else stringResource(R.string.iptv_manual_recording_time_hint_12h),
            confirmLabel = stringResource(R.string.iptv_manual_recording_set),
            onDismiss = { editing = null },
            onConfirm = { text ->
                parseTime(text)?.let { minuteOfDay = it; problem = null }
                    ?: run { problem = badTimeError.format(text) }
                editing = null
            }
        )
        "name" -> TextInputDialog(
            title = stringResource(R.string.iptv_manual_recording_name_title),
            initial = customName ?: "",
            hint = defaultName,
            confirmLabel = stringResource(R.string.iptv_manual_recording_set),
            onDismiss = { editing = null },
            onConfirm = { text -> customName = text.trim().ifBlank { null }; editing = null }
        )
    }
}

@Composable
private fun KeywordRecordingDialog(
    channelName: String,
    onKeyword: suspend (String) -> KeywordRecordingResult,
    onAdded: () -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val field = remember { FocusRequester() }
    val saveButton = remember { FocusRequester() }
    val cancelButton = remember { FocusRequester() }
    val addedMessage = stringResource(R.string.iptv_keyword_recording_dialog_added)

    fun save() {
        if (saving) return
        val term = text.trim()
        if (term.isEmpty()) {
            problem = R.string.iptv_keyword_recording_dialog_invalid
            return
        }
        saving = true
        problem = null
        keyboard?.hide()
        scope.launch {
            problem = try {
                when (onKeyword(term)) {
                    KeywordRecordingResult.ADDED -> {
                        LiveTvNotice.show(addedMessage)
                        onAdded()
                        return@launch
                    }
                    KeywordRecordingResult.ALREADY_EXISTS -> R.string.iptv_keyword_recording_dialog_duplicate
                    KeywordRecordingResult.INVALID -> R.string.iptv_keyword_recording_dialog_invalid
                }
            } catch (e: CancellationException) {
                saving = false
                throw e
            } catch (_: Exception) {
                R.string.iptv_keyword_recording_dialog_save_failed
            }
            saving = false
        }
    }

    LiveDialog(onDismiss = { if (!saving) onDismiss() }) {
        LiveText(stringResource(R.string.iptv_keyword_recording_dialog_title), size = 20.sp, weight = FontWeight.Bold)
        LiveText(channelName, size = 15.sp, color = NuvioTheme.colors.TextSecondary)
        Spacer(Modifier.height(8.dp))
        LiveText(
            stringResource(R.string.iptv_keyword_recording_dialog_description),
            size = 13.sp, color = NuvioTheme.colors.TextSecondary, maxLines = 3
        )
        Spacer(Modifier.height(12.dp))
        // Down leaves the text editor instead of moving the cursor.
        Box(Modifier.onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                saveButton.requestFocus()
                true
            } else false
        }) {
            LiveTextField(
                value = text,
                onValueChange = { if (!saving) { text = it; problem = null } },
                hint = stringResource(R.string.iptv_keyword_recording_dialog_hint),
                focusRequester = field,
                onDone = ::save
            )
        }
        problem?.let {
            Spacer(Modifier.height(8.dp))
            LiveText(stringResource(it), color = NuvioTheme.colors.Error, size = 14.sp, maxLines = 3)
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LiveFocusRow(modifier = Modifier.focusRequester(saveButton).focusProperties {
                up = field; right = cancelButton
            }, onClick = ::save) { focused ->
                LiveText(stringResource(if (saving) R.string.action_saving else R.string.action_save), color = focusedTextColor(focused))
            }
            LiveFocusRow(modifier = Modifier.focusRequester(cancelButton).focusProperties {
                up = field; left = saveButton
            }, onClick = { if (!saving) onDismiss() }) { focused ->
                LiveText(stringResource(R.string.action_cancel), color = focusedTextColor(focused))
            }
        }
    }
    LaunchedEffect(Unit) { delay(80); runCatching { field.requestFocus() } }
}

private val REPEATS = listOf(
    R.string.iptv_manual_recording_repeat_never,
    R.string.iptv_manual_recording_repeat_every_day,
    R.string.iptv_manual_recording_repeat_weekdays,
    R.string.iptv_manual_recording_repeat_weekends,
    R.string.iptv_manual_recording_repeat_custom
)

/** The next start at [minuteOfDay] on one of [days], from [now] on. */
private fun nextAiring(now: Long, minuteOfDay: Int, days: Set<Int>): Long {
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

/** Picking the days a recording repeats on: OK ticks a day. */
@Composable
private fun RepeatDaysPicker(selected: Set<Int>, onToggle: (Int) -> Unit, onDone: () -> Unit) {
    val first = remember { FocusRequester() }
    val names = remember { java.text.DateFormatSymbols.getInstance().weekdays }
    LiveDialog(onDismiss = onDone, width = 420.dp) {
        LiveText(stringResource(R.string.iptv_manual_recording_repeat_on), size = 20.sp, weight = FontWeight.Bold)
        LiveText(stringResource(R.string.iptv_manual_recording_ok_ticks_day), color = NuvioTheme.colors.TextSecondary, size = 13.sp)
        Spacer(Modifier.height(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // Monday first, Sunday last.
            listOf(2, 3, 4, 5, 6, 7, 1).forEachIndexed { i, d ->
                MenuItem(
                    (if (d in selected) "✓  " else "     ") + names[d],
                    if (i == 0) Modifier.focusRequester(first) else Modifier
                ) { onToggle(d) }
            }
            Spacer(Modifier.height(6.dp))
            MenuItem(stringResource(R.string.iptv_manual_recording_done), onClick = onDone)
        }
    }
    LaunchedEffect(Unit) { delay(60); runCatching { first.requestFocus() } }
}

/**
 * "8:30 PM", "8.30pm", "20:30", "2030", "8pm" → minutes after midnight. Also the time as the form
 * itself writes it in the app's language ("8:30 p. m.", "8:30 ÖS"), which the box opens with.
 */
internal fun parseTime(raw: String, locale: Locale = Locale.getDefault()): Int? {
    runCatching {
        val format = SimpleDateFormat("h:mm a", locale).apply { isLenient = false }
        val at = java.text.ParsePosition(0)
        val text = raw.trim()
        val parsed = format.parse(text, at)
        if (parsed != null && at.index == text.length) {
            val cal = Calendar.getInstance().apply { time = parsed }
            return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        }
    }
    val t = raw.trim().lowercase(Locale.US).replace(".", ":").replace(" ", "")
    val pm = t.endsWith("pm") || t.endsWith("p")
    val am = t.endsWith("am") || t.endsWith("a")
    val digits = t.removeSuffix("pm").removeSuffix("am").removeSuffix("p").removeSuffix("a")
    val (h, m) = when {
        ':' in digits -> digits.substringBefore(':').toIntOrNull() to digits.substringAfter(':').toIntOrNull()
        digits.length in 3..4 -> digits.dropLast(2).toIntOrNull() to digits.takeLast(2).toIntOrNull()
        else -> digits.toIntOrNull() to 0
    }
    var hour = h ?: return null
    val minute = m ?: return null
    if (minute !in 0..59) return null
    if (pm || am) {
        if (hour !in 1..12) return null
        if (hour == 12) hour = 0
        if (pm) hour += 12
    } else if (hour !in 0..23) return null
    return hour * 60 + minute
}

/** One setting: its name on the left, the value on the right; ◀ ▶ change it. */
/** Which channel it's for: only to read, so the highlight doesn't stop on it. */
@Composable
private fun ChannelRow(name: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        LiveText(stringResource(R.string.iptv_manual_recording_channel), color = NuvioTheme.colors.TextSecondary, size = 15.sp, modifier = Modifier.width(120.dp))
        LiveText(name, color = NuvioTheme.colors.TextPrimary, size = 16.sp, weight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun ValueRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    onChange: ((Int) -> Unit)?,
    onClick: () -> Unit
) {
    // Arabic and Hebrew mirror the row, so the arrows and their keys swap too.
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val back = if (rtl) Key.DirectionRight else Key.DirectionLeft
    val forward = if (rtl) Key.DirectionLeft else Key.DirectionRight
    LiveFocusRow(
        modifier = modifier
            .fillMaxWidth()
            .onPreviewKeyEvent { e ->
                if (onChange == null || e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.key) {
                    back -> { onChange(-1); true }
                    forward -> { onChange(1); true }
                    else -> false
                }
            },
        onClick = onClick
    ) { f ->
        LiveText(label, color = focusedTextColor(f).copy(alpha = 0.75f), size = 15.sp, modifier = Modifier.width(120.dp))
        LiveSteppedValue(value, onChange != null && f, focusedTextColor(f), 16.sp, FontWeight.SemiBold, Modifier.weight(1f))
    }
}

/**
 * Picking the channel for a new recording from the Recordings screen: your favorites, then
 * channels you watched recently. Any other channel: long-press it in the guide.
 */
@Composable
internal fun ManualRecordingChannelPicker(
    channels: List<LiveChannel>,
    onPick: (LiveChannel) -> Unit,
    onDismiss: () -> Unit
) {
    val first = remember { FocusRequester() }
    LiveDialog(onDismiss = onDismiss, width = 520.dp) {
        LiveText(stringResource(R.string.iptv_manual_recording_new_title), size = 20.sp, weight = FontWeight.Bold)
        LiveText(
            stringResource(R.string.iptv_manual_recording_picker_description),
            color = NuvioTheme.colors.TextSecondary, size = 13.sp, maxLines = 3
        )
        Spacer(Modifier.height(12.dp))
        if (channels.isEmpty()) {
            LiveText(stringResource(R.string.iptv_manual_recording_picker_empty), color = NuvioTheme.colors.TextSecondary)
            Spacer(Modifier.height(8.dp))
            MenuItem(stringResource(R.string.action_close), Modifier.focusRequester(first), onDismiss)
        } else {
            LazyColumn(modifier = Modifier.heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(channels, key = { it.key }) { ch ->
                    MenuItem(
                        stringResource(R.string.iptv_manual_recording_channel_label, ch.number, ch.name),
                        if (ch.key == channels.first().key) Modifier.focusRequester(first) else Modifier
                    ) { onPick(ch) }
                }
            }
        }
    }
    LaunchedEffect(Unit) { delay(60); runCatching { first.requestFocus() } }
}

/** What the times screen shows and has been changed to, for both looks. */
internal class PickedTimesState(
    range: TimeRange,
    private val show: com.nuvio.tv.livetv.model.EpgProgram?,
    private val showTitle: String?,
    private val dayText: (Long) -> String,
    private val clock: (Long) -> String,
    private val fallbackName: (Long) -> String,
) {
    var range by mutableStateOf(range)
    var naming by mutableStateOf(false)
    private var customName by mutableStateOf<String?>(null)

    val day: String get() = dayText(range.startMs)
    val start: String get() = clock(range.startMs)
    /** With its day when that's another one than the start's. */
    val stop: String get() = clock(range.stopMs).let { if (dayText(range.stopMs) == day) it else "$it (${dayText(range.stopMs)})" }
    /** The show's title while the times still touch it; moved right away from it, the channel and the time. */
    val name: String
        get() = customName ?: showTitle?.takeIf { show != null && PickedTimes("", range.startMs, range.stopMs).overlaps(show) }
            ?: fallbackName(range.startMs)

    fun rename(text: String) { customName = text.trim().ifBlank { null } }
    fun picked() = PickedTimes(name, range.startMs, range.stopMs)
}

@Composable
internal fun rememberPickedTimes(request: TimesRequest, use24h: Boolean): PickedTimesState {
    val context = androidx.compose.ui.platform.LocalContext.current
    return remember(request) {
        val now = System.currentTimeMillis()
        val clock = SimpleDateFormat(if (use24h) "HH:mm" else "h:mm a", Locale.getDefault())
        val date = SimpleDateFormat("EEE d MMM", Locale.getDefault())
        val weekday = SimpleDateFormat("EEE", Locale.getDefault())
        PickedTimesState(
            range = TimeRange.of(request, now),
            show = request.program,
            showTitle = request.program?.title?.takeUnless { com.nuvio.tv.livetv.data.LiveTvRepository.isPlaceholderTitle(it) }
                ?.let { com.nuvio.tv.livetv.ui.titleMarks(it).title },
            dayText = { ms ->
                when (RecordingChange("", ms, ms).dayOffset(now)) {
                    0 -> context.getString(R.string.iptv_manual_recording_today)
                    1 -> context.getString(R.string.iptv_manual_recording_tomorrow)
                    else -> date.format(Date(ms))
                }
            },
            clock = { clock.format(Date(it)) },
            fallbackName = { ms ->
                context.getString(R.string.iptv_manual_recording_default_name_day, request.channel.name, weekday.format(Date(ms)), clock.format(Date(ms)))
            },
        )
    }
}

/** A start and an end for [request], in the classic look (see MuiPickTimes). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PickTimesDialog(
    request: TimesRequest,
    use24h: Boolean,
    onDone: (TimesRequest, PickedTimes) -> Unit,
    onDismiss: () -> Unit,
) {
    val state = rememberPickedTimes(request, use24h)
    val go = remember { FocusRequester() }
    val now = request.kind == TimesRequest.Kind.NOW
    val play = request.kind == TimesRequest.Kind.PLAY_BETWEEN
    LiveDialog(onDismiss = onDismiss, width = 520.dp) {
        LiveText(com.nuvio.tv.livetv.ui.timesTitle(request.kind), size = 20.sp, weight = FontWeight.Bold)
        LiveText(stringResource(R.string.iptv_times_hint), color = NuvioTheme.colors.TextSecondary, size = 13.sp)
        Spacer(Modifier.height(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ChannelRow(request.channel.name)
            if (!now) ValueRow(stringResource(R.string.iptv_manual_recording_day), state.day,
                onChange = { state.range = state.range.stepDay(it) }, onClick = { state.range = state.range.stepDay(1) })
            if (!now) ValueRow(stringResource(R.string.iptv_manual_recording_start_time), state.start,
                onChange = { state.range = state.range.stepStart(it) }, onClick = { state.range = state.range.stepStart(1) })
            else ValueRow(stringResource(R.string.iptv_manual_recording_start_time), stringResource(R.string.iptv_times_now), onChange = null, onClick = {})
            ValueRow(stringResource(R.string.iptv_times_end_time), state.stop,
                modifier = if (play) Modifier.focusProperties { down = go } else Modifier,
                onChange = { state.range = state.range.stepStop(it) }, onClick = { state.range = state.range.stepStop(1) })
            if (!play) ValueRow(stringResource(R.string.iptv_manual_recording_name), state.name,
                modifier = Modifier.focusProperties { down = go }, onChange = null, onClick = { state.naming = true })
        }
        Spacer(Modifier.height(6.dp))
        LiveText(com.nuvio.tv.livetv.ui.timesNote(request.kind, state.range.stopMs - state.range.startMs),
            color = NuvioTheme.colors.TextSecondary, size = 13.sp, maxLines = 3)
        Spacer(Modifier.height(12.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LiveFocusRow(modifier = Modifier.focusRequester(go), onClick = { onDone(request, state.picked()) }) { f ->
                LiveText(com.nuvio.tv.livetv.ui.timesConfirm(request.kind), color = focusedTextColor(f))
            }
            LiveFocusRow(onClick = onDismiss) { f -> LiveText(stringResource(R.string.action_cancel), color = focusedTextColor(f)) }
        }
    }
    LaunchedEffect(Unit) { delay(60); runCatching { go.requestFocus() } }
    if (state.naming) TextInputDialog(
        title = stringResource(R.string.iptv_manual_recording_name_title),
        initial = state.name,
        hint = state.name,
        confirmLabel = stringResource(R.string.iptv_manual_recording_set),
        onDismiss = { state.naming = false },
        onConfirm = { text -> state.rename(text); state.naming = false }
    )
}
