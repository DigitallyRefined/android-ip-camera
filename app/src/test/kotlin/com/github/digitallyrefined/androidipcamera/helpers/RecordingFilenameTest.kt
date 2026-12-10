package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingFilenameTest {

    @Test
    fun `detection labels are appended before the extension`() {
        assertEquals(
            "2026-12-07-101500-motion-person-dog-car.mp4",
            RecordingFilename.append(
                "2026-12-07-101500-motion.mp4",
                listOf("person", "dog", "car"),
            ),
        )
    }

    @Test
    fun `labels are sanitized and deduplicated in detection order`() {
        assertEquals(
            listOf("person", "traffic-light"),
            RecordingFilename.tags(listOf("Person", " person ", "Traffic Light", "traffic-light")),
        )
        assertEquals(
            "clip-motion-person.mp4",
            RecordingFilename.append("clip-motion.mp4", listOf("Person", "person")),
        )
    }

    @Test
    fun `blank labels leave the name unchanged`() {
        assertEquals(
            "2026-12-07-101500-motion.mp4",
            RecordingFilename.append("2026-12-07-101500-motion.mp4", emptyList()),
        )
        assertEquals(
            "2026-12-07-101500-motion.mp4",
            RecordingFilename.append("2026-12-07-101500-motion.mp4", listOf(" ", "---")),
        )
    }

    @Test
    fun `names without an extension still get tags`() {
        assertEquals(
            "clip-person",
            RecordingFilename.append("clip", listOf("person")),
        )
    }
}
