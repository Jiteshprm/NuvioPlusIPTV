package com.nuvio.tv.livetv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Icon
import com.nuvio.tv.R
import com.nuvio.tv.livetv.model.ChannelGroup
import com.nuvio.tv.livetv.model.ChannelSort
import com.nuvio.tv.livetv.model.FavoriteSeparator
import com.nuvio.tv.livetv.model.FavoriteSeparators
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.mui.MuiItem
import com.nuvio.tv.livetv.mui.MuiMenu
import com.nuvio.tv.livetv.mui.MuiTextPrompt
import com.nuvio.tv.ui.theme.NuvioTheme

/** The pictures a separator can have, by the name they're saved under. */
internal val SEPARATOR_ICONS: List<Triple<String, ImageVector, Int>> = listOf(
    Triple("star", Icons.Filled.Star, R.string.fav_separator_icon_star),
    Triple("tv", Icons.Filled.Tv, R.string.fav_separator_icon_tv),
    Triple("news", Icons.Filled.Newspaper, R.string.fav_separator_icon_news),
    Triple("sports", Icons.Filled.SportsSoccer, R.string.fav_separator_icon_sports),
    Triple("movies", Icons.Filled.Movie, R.string.fav_separator_icon_movies),
    Triple("series", Icons.Filled.Theaters, R.string.fav_separator_icon_series),
    Triple("music", Icons.Filled.MusicNote, R.string.fav_separator_icon_music),
    Triple("kids", Icons.Filled.ChildCare, R.string.fav_separator_icon_kids),
    Triple("documentary", Icons.Filled.Science, R.string.fav_separator_icon_documentary),
    Triple("world", Icons.Filled.Public, R.string.fav_separator_icon_world),
    Triple("comedy", Icons.Filled.EmojiEmotions, R.string.fav_separator_icon_comedy),
    Triple("food", Icons.Filled.Restaurant, R.string.fav_separator_icon_food),
    Triple("home", Icons.Filled.Home, R.string.fav_separator_icon_home),
    Triple("shopping", Icons.Filled.ShoppingCart, R.string.fav_separator_icon_shopping),
    Triple("cars", Icons.Filled.DirectionsCar, R.string.fav_separator_icon_cars),
    Triple("travel", Icons.Filled.Flight, R.string.fav_separator_icon_travel),
    Triple("radio", Icons.Filled.Radio, R.string.fav_separator_icon_radio),
    Triple("flag", Icons.Filled.Flag, R.string.fav_separator_icon_flag),
    Triple("heart", Icons.Filled.Favorite, R.string.fav_separator_icon_heart),
)

/**
 * The separators of the list on screen, under the key of the channel each is drawn above (see
 * [FavoriteSeparators.above]). Only Favorites has them, and only in your own order: sorted by name or number,
 * the channels under a heading would be any channels.
 */
@Composable
internal fun rememberFavoriteSeparators(viewModel: LiveTvViewModel, groupId: String?, channels: List<LiveChannel>): Map<String, List<FavoriteSeparator>> {
    val user by viewModel.userState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val shown = groupId == ChannelGroup.FAVORITES && user.favoriteSeparators.isNotEmpty() &&
        (settings.channelSort == ChannelSort.PLAYLIST || ChannelGroup.FAVORITES in user.ownOrderLists)
    return remember(shown, channels, user.favoriteSeparators, user.favorites) {
        if (shown) FavoriteSeparators.above(user.favoriteSeparators, user.favorites, channels.map { it.key }) else emptyMap()
    }
}

/** The [separators] above channel [key], drawn as part of its row in the list, so the rows still count channels only. */
@Composable
internal fun SeparatorsAbove(separators: Map<String, List<FavoriteSeparator>>, key: String, height: Dp = 44.dp, icon: Dp = 22.dp, slot: Dp = 36.dp, start: Dp = 10.dp, text: TextUnit = 15.sp) {
    if (separators.isEmpty()) return
    separators[key]?.forEach { FavoriteSeparatorRow(it, height, icon, slot, start, text) }
}

/** Its picture where a channel has its logo, its text where a channel has its name, and a line to the end of the row. */
@Composable
private fun FavoriteSeparatorRow(separator: FavoriteSeparator, height: Dp, icon: Dp, slot: Dp, start: Dp, text: TextUnit) {
    val color = if (ModernLook.on) com.nuvio.tv.livetv.mui.Mui.accent else NuvioTheme.colors.Secondary
    Row(Modifier.fillMaxWidth().height(height).padding(start = start, end = start), verticalAlignment = Alignment.CenterVertically) {
        SEPARATOR_ICONS.firstOrNull { it.first == separator.icon }?.let { (_, picture, _) ->
            Box(Modifier.width(slot), contentAlignment = Alignment.Center) { Icon(picture, contentDescription = null, tint = color, modifier = Modifier.size(icon)) }
            Spacer(Modifier.width(10.dp))
        }
        LiveText(separator.text, color = color, size = text, weight = FontWeight.Bold, modifier = Modifier.weight(1f, fill = false))
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(0.35f).height(1.dp).background(color.copy(alpha = 0.35f)))
    }
}

/** A separator to put above channel [key]. */
internal fun newSeparator(key: String) = FavoriteSeparator("f" + System.nanoTime(), "", "", key)

/** The separators the menu of [channel] can change: those above it, and below it when it's the last of [channels]. */
internal fun Map<String, List<FavoriteSeparator>>.of(channel: LiveChannel, channels: List<LiveChannel>): List<FavoriteSeparator> =
    this[channel.key].orEmpty() + if (channels.lastOrNull()?.key == channel.key) this[FavoriteSeparators.END].orEmpty() else emptyList()

/** After scrolling down to row [index]: all of it is on screen, also when it's taller than the others (a separator above it). */
internal suspend fun LazyListState.showWhole(index: Int) {
    val row = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val hidden = row.offset + row.size - layoutInfo.viewportEndOffset
    if (hidden > 0) scrollBy(hidden.toFloat())
}

/** Adding or changing a separator: its text, then its picture. */
@Composable
internal fun FavoriteSeparatorEditor(viewModel: LiveTvViewModel, separator: FavoriteSeparator, onBack: () -> Unit, onDone: () -> Unit) {
    var text by remember { mutableStateOf<String?>(null) }
    val title = stringResource(R.string.fav_separator_text)
    val hint = stringResource(R.string.fav_separator_text_hint)
    val named = text
    fun named(t: String) { if (t.isBlank()) onBack() else text = t.trim() }
    if (named == null) {
        if (ModernLook.on) MuiTextPrompt(title = title, initial = separator.text, hint = hint, onDone = ::named, onClose = onBack)
        else TextInputDialog(title = title, initial = separator.text, hint = hint, confirmLabel = stringResource(R.string.action_save), onDismiss = onBack, onConfirm = ::named)
        return
    }
    fun pick(icon: String) { viewModel.saveSeparator(separator.copy(text = named, icon = icon)); onDone() }
    val none = stringResource(R.string.fav_separator_icon_none)
    val choices = SEPARATOR_ICONS.map { (id, picture, name) -> Triple(id, picture as ImageVector?, stringResource(name)) } + Triple("", null, none)
    // A new one starts on the first picture, a changed one on its own.
    val current = choices.indexOfFirst { it.first == separator.icon && separator.text.isNotEmpty() }.coerceAtLeast(0)
    val pickIcon = stringResource(R.string.fav_separator_icon)
    if (ModernLook.on) MuiMenu(
        title = pickIcon, subtitle = named, focusIndex = current, onClose = onBack,
        items = choices.map { (id, picture, name) -> MuiItem(name, icon = picture) { pick(id) } },
    ) else {
        val first = remember { FocusRequester() }
        LiveDialog(onDismiss = onBack, width = 420.dp) {
            LiveText(pickIcon, size = 20.sp, weight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp), state = androidx.compose.foundation.lazy.rememberLazyListState(current)) {
                itemsIndexed(choices) { i, (id, picture, name) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(36.dp)) { picture?.let { Icon(it, contentDescription = null, tint = NuvioTheme.colors.Secondary, modifier = Modifier.size(22.dp)) } }
                        MenuItem(name, if (i == current) Modifier.focusRequester(first) else Modifier) { pick(id) }
                    }
                }
            }
        }
        LaunchedEffect(Unit) { kotlinx.coroutines.delay(60); runCatching { first.requestFocus() } }
    }
}
