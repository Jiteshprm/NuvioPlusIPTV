package com.nuvio.tv.livetv.ondemand

import com.nuvio.tv.livetv.model.ChannelNameEditor
import com.nuvio.tv.livetv.model.LiveTvSettings

/** Display policy only: provider names remain unchanged in storage, queries and parental checks. */
data class VodGroupNames(val enabled: Boolean, val removals: String) {
    private val terms = if (enabled) ChannelNameEditor.terms(removals) else emptyList()

    fun display(providerName: String, manualName: String? = null): String =
        manualName?.takeIf { it.isNotBlank() }
            ?: ChannelNameEditor.clean(providerName, terms).takeIf { it.isNotBlank() }
            ?: providerName

    companion object {
        fun from(settings: LiveTvSettings) = VodGroupNames(settings.cleanVodGroupNames, settings.nameRemovals)
    }
}

/** "Action  ·  MegaTv": a group's name with its provider's ([uid] "movie:<playlist>:<category>"); Tidy View's own rows have none. */
internal fun vodRowTitle(name: String, uid: String, providers: Map<String, String>): String =
    uid.split(':', limit = 3).getOrNull(1)?.let { providers[it] }?.takeIf { it.isNotBlank() }?.let { "$name  ·  $it" } ?: name
