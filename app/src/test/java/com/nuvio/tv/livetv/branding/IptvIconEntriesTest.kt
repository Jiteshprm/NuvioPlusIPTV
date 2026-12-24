package com.nuvio.tv.livetv.branding

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.MainActivity
import com.nuvio.tv.domain.model.AppIconOption
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

/** The launcher entries: a test build's have names of their own, so launchers don't take the two apps for one. */
class IptvIconEntriesTest {
    private val normal = iptvIconEntries(testBuild = false)
    private val test = iptvIconEntries(testBuild = true)

    @Test fun `every icon color has an entry that opens the app, in both kinds of build`() {
        for (entries in listOf(normal, test)) {
            assertEquals(AppIconOption.entries.toSet(), entries.keys)
            assertEquals(entries.size, entries.values.toSet().size)
            for (name in entries.values) {
                assertTrue(name, MainActivity::class.java.isAssignableFrom(Class.forName(name, false, javaClass.classLoader)))
            }
        }
    }

    @Test fun `the test app shares no entry name with the app, whose names stay as they were`() {
        assertTrue((normal.values intersect test.values.toSet()).isEmpty())
        // Changing these would drop the app from people's home screens on an update.
        assertEquals("com.nuvio.tv.livetv.branding.IptvIconDefault", normal[AppIconOption.ORIGINAL])
        assertEquals("com.nuvio.tv.livetv.branding.IptvIconGraphite", normal[AppIconOption.GRAPHITE])
    }

    @Test fun `the manifest has the entries the icon picker switches between`() {
        val manifest = sequenceOf("src/full/AndroidManifest.xml", "app/src/full/AndroidManifest.xml").map(::File).first { it.isFile }
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest).getElementsByTagName("activity")
        val names = (0 until nodes.length).map { nodes.item(it).attributes.getNamedItem("android:name").nodeValue }
        for ((entry, entries) in listOf("IptvIcon" to normal, "IptvTestIcon" to test)) {
            assertEquals(entries.values.toSet(), names.filter { "iptvIconEntry" in it }.map { it.replace("\${iptvIconEntry}", entry) }.toSet())
        }
    }
}
