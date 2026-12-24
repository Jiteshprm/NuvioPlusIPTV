package com.nuvio.tv.livetv.branding

import com.nuvio.tv.MainActivity
import com.nuvio.tv.domain.model.AppIconOption

/*
 * Live TV fork: launcher entries with the "Nuvio + IPTV" icon and banner, one per icon color.
 * Exactly one launcher entry is enabled at a time (see AppIconManager): the original Nuvio
 * icon in the chosen color, or this "+ IPTV" version of it.
 */
class IptvIconDefault : MainActivity()
class IptvIconArcticBlue : MainActivity()
class IptvIconEmerald : MainActivity()
class IptvIconRoseGold : MainActivity()
class IptvIconCopper : MainActivity()
class IptvIconGraphite : MainActivity()

/*
 * The same entries in a test build ("Nuvio + IPTV Test"). Some launchers (LineageOS's Catapult) take
 * two apps whose entries have the same class name for one app, and leave the second one out.
 */
class IptvTestIconDefault : MainActivity()
class IptvTestIconArcticBlue : MainActivity()
class IptvTestIconEmerald : MainActivity()
class IptvTestIconRoseGold : MainActivity()
class IptvTestIconCopper : MainActivity()
class IptvTestIconGraphite : MainActivity()

/** The "+ IPTV" launcher entry of each icon color, as the manifest names them (iptvIconEntry in build.gradle.kts). */
internal fun iptvIconEntries(testBuild: Boolean): Map<AppIconOption, String> {
    val entry = "com.nuvio.tv.livetv.branding." + if (testBuild) "IptvTestIcon" else "IptvIcon"
    return mapOf(
        AppIconOption.ORIGINAL to "${entry}Default",
        AppIconOption.ARCTIC_BLUE to "${entry}ArcticBlue",
        AppIconOption.EMERALD to "${entry}Emerald",
        AppIconOption.ROSE_GOLD to "${entry}RoseGold",
        AppIconOption.COPPER to "${entry}Copper",
        AppIconOption.GRAPHITE to "${entry}Graphite"
    )
}
