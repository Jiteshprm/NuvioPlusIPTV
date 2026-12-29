package com.nuvio.tv.livetv.record

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingLogTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun File.said() = File(this, "log.txt").readLines().map { it.substringAfter("  ") }

    @Test fun `links are told apart without their address or login`() {
        val told = mapOf(
            "http://tv.example.com:8080/timeshift/me/secret/97/2026-12-27:20-58/4736.m3u8" to "replay link (.m3u8), channel 4736, 97 min from 2026-12-27:20-58",
            "http://tv.example.com/timeshift/me/secret/97/2026-12-27:20-58/4736" to "replay link, channel 4736, 97 min from 2026-12-27:20-58",
            "http://tv.example.com/streaming/timeshift.php?username=me&password=secret&stream=8033&start=2026-12-28:22-40&duration=219" to "replay link (timeshift.php), channel 8033, 219 min from 2026-12-28:22-40",
            "http://tv.example.com/live/me/secret/4736.ts?token=secret" to "link (.ts)",
            "http://tv.example.com/me/secret" to "link", "http://tv.example.com" to "link",
        )
        told.forEach { (url, words) -> assertEquals(words, RecordingLog.link(url)) }
        assertEquals("Failed at (link) today", RecordingLog.clean("Failed at http://tv.example.com/me/secret/1.ts today"))
        assertEquals("Unable to resolve host \"(address)\": No address", RecordingLog.clean("Unable to resolve host \"tv.example.com\": No address"))
        assertEquals("failed to connect to (address) after 15000ms", RecordingLog.clean("failed to connect to tv.example.com/10.0.0.5:80 after 15000ms"))
        assertEquals("Read timed out. Try 2", RecordingLog.clean("Read timed out. Try 2"))
    }

    @Test fun `repeats are counted, and it never grows without end`() {
        val dir = temporary.newFolder(); val log = RecordingLog(dir)
        log.add("One"); repeat(5) { log.add("Refused") }; log.add("Two"); log.end("Finished")
        assertEquals(listOf("One", "Refused", "(again 4 times)", "Two", "Finished"), dir.said())
        assertTrue(File(dir, "log.txt").readLines().first().matches(Regex("""\d{4}-\d\d-\d\d \d\d:\d\d:\d\d  One""")))
        val long = temporary.newFolder(); RecordingLog(long).run { repeat(3_000) { add("Line $it") }; end("Finished") }
        assertEquals(1_002, long.said().size); assertEquals(listOf("(more left out)", "Finished"), long.said().takeLast(2))
    }

    @Test fun `a deleted recording stays deleted, and the log is never taken for part of it`() {
        val dir = temporary.newFolder(); val log = RecordingLog(dir); log.add("One"); dir.deleteRecursively(); log.end("Finished")
        assertFalse(dir.exists()); assertTrue(RecordingFiles.isMeta(File("log.txt"))); assertFalse(RecordingFiles.isMeta(File("Show.ts")))
    }
}
