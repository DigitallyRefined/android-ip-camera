package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingEventConfigTest {

    @Test
    fun `defaults record on video motion only`() {
        val config = RecordingEventConfig.DEFAULT
        assertTrue(config.video)
        assertFalse(config.audio)
        assertTrue(config.any)
        assertFalse(config.person)
    }

    @Test
    fun `normalisation keeps a source and a type selected`() {
        val config = RecordingEventConfig(
            video = false,
            audio = false,
            any = false,
        ).normalized()
        assertTrue(config.video)
        assertTrue(config.any)

        val audioOnly = RecordingEventConfig(
            video = false,
            audio = true,
            any = false,
        ).normalized()
        assertTrue(audioOnly.audio)
        assertTrue(audioOnly.any)
        assertFalse(audioOnly.video)
    }

    @Test
    fun `json round trip keeps the shared event types`() {
        val config = RecordingEventConfig(
            video = true,
            audio = true,
            any = false,
            person = true,
            vehicle = true,
        )
        val decoded = RecordingEventConfig.parse(config.toJsonObject().toString())
        assertEquals(config, decoded)
        assertTrue(decoded.needsObjectDetection())
        assertTrue(decoded.needsSoundClassification())
    }

    @Test
    fun `object labels map to recording categories`() {
        assertEquals(RecordingEventCategory.PERSON, DetectionClassPolicy.categoryFor("person"))
        assertEquals(RecordingEventCategory.ANIMAL, DetectionClassPolicy.categoryFor("dog"))
        assertEquals(RecordingEventCategory.ANIMAL, DetectionClassPolicy.categoryFor("cow"))
        assertEquals(RecordingEventCategory.VEHICLE, DetectionClassPolicy.categoryFor("car"))
        assertEquals(RecordingEventCategory.VEHICLE, DetectionClassPolicy.categoryFor("truck"))
        assertEquals(null, DetectionClassPolicy.categoryFor("chair"))
    }

    @Test
    fun `sound labels map to recording categories`() {
        assertEquals(RecordingEventCategory.PERSON, SoundEventClassPolicy.categoryFor("Speech"))
        assertEquals(RecordingEventCategory.PERSON, SoundEventClassPolicy.categoryFor("Conversation"))
        assertEquals(RecordingEventCategory.VEHICLE, SoundEventClassPolicy.categoryFor("Car"))
        assertEquals(RecordingEventCategory.VEHICLE, SoundEventClassPolicy.categoryFor("Truck"))
        assertEquals(RecordingEventCategory.ANIMAL, SoundEventClassPolicy.categoryFor("Bark"))
        assertEquals(RecordingEventCategory.ANIMAL, SoundEventClassPolicy.categoryFor("Meow"))
        assertEquals(null, SoundEventClassPolicy.categoryFor("Music"))
        assertEquals(null, SoundEventClassPolicy.categoryFor(null))
    }
}
