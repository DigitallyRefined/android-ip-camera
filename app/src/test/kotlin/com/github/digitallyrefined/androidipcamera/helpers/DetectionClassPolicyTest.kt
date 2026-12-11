package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectionClassPolicyTest {

    private fun detections() = listOf(
        DetectionClassPolicy.Detection("person", 0.91f),
        DetectionClassPolicy.Detection("dog", 0.88f),
        DetectionClassPolicy.Detection("car", 0.72f),
        DetectionClassPolicy.Detection("chair", 0.99f),
        DetectionClassPolicy.Detection("person", 0.40f),
    )

    @Test
    fun `allow list follows the group toggles`() {
        assertEquals(
            listOf("person", "bicycle", "car", "motorcycle", "bus", "truck"),
            DetectionClassPolicy.allowList(true, false, true),
        )
        assertEquals(
            listOf("cat", "dog", "bird", "horse", "sheep", "cow"),
            DetectionClassPolicy.allowList(false, true, false),
        )
        assertEquals(DetectionClassPolicy.ALLOWED_CLASSES, DetectionClassPolicy.allowList(true, true, true))
        assertTrue(DetectionClassPolicy.allowList(false, false, false).isEmpty())
    }

    @Test
    fun `filter accepts only allowed classes at the confidence floor`() {
        assertEquals(
            listOf("person", "dog", "car"),
            DetectionClassPolicy.filter(detections(), 50),
        )
        assertEquals(
            listOf("person", "dog"),
            DetectionClassPolicy.filter(detections(), 85),
        )
        assertEquals(
            listOf("person", "car"),
            DetectionClassPolicy.filter(detections(), 50, DetectionClassPolicy.allowList(true, false, true)),
        )
    }

    @Test
    fun `defaults notify motion only`() {
        val defaults = MlNotificationConfig()
        assertTrue(defaults.motion)
        assertFalse(defaults.people)
        assertFalse(defaults.animals)
        assertFalse(defaults.vehicles)
        assertFalse(defaults.classNotifications)
        assertTrue(defaults.allowList.isEmpty())
        assertTrue(defaults.classLabels(detections(), 50).isEmpty())
    }

    @Test
    fun `notification switches are independent`() {
        val motionOnly = MlNotificationConfig(
            motion = true,
            people = false,
            animals = false,
            vehicles = false,
        )
        assertTrue(motionOnly.motion)
        assertFalse(motionOnly.classNotifications)
        assertTrue(motionOnly.allowList.isEmpty())

        val peopleOnly = MlNotificationConfig(
            motion = false,
            people = true,
            animals = false,
            vehicles = false,
        )
        assertFalse(peopleOnly.motion)
        assertTrue(peopleOnly.classNotifications)
        assertEquals(listOf("person"), peopleOnly.allowList)

        val animalsOnly = MlNotificationConfig(
            motion = false,
            people = false,
            animals = true,
            vehicles = false,
        )
        assertEquals(DetectionClassPolicy.allowList(false, true, false), animalsOnly.allowList)

        val vehiclesOnly = MlNotificationConfig(
            motion = false,
            people = false,
            animals = false,
            vehicles = true,
        )
        assertEquals(DetectionClassPolicy.allowList(false, false, true), vehiclesOnly.allowList)

        val none = MlNotificationConfig(
            motion = false,
            people = false,
            animals = false,
            vehicles = false,
        )
        assertFalse(none.classNotifications)
        assertTrue(none.allowList.isEmpty())
    }

    @Test
    fun `class notifications filter by the enabled types`() {
        val peopleAndVehicles = MlNotificationConfig(
            motion = false,
            people = true,
            animals = false,
            vehicles = true,
        )
        assertEquals(
            listOf("person", "car"),
            peopleAndVehicles.classLabels(detections(), 50),
        )
        assertTrue(peopleAndVehicles.classLabels(detections(), 95).isEmpty())
    }

    @Test
    fun `empty detections or a high floor suppress`() {
        assertTrue(DetectionClassPolicy.filter(emptyList(), 10).isEmpty())
        assertTrue(DetectionClassPolicy.filter(detections(), 100).isEmpty())
    }

    @Test
    fun `face notifications are presence only and do not require the object model`() {
        val facesOnly = MlNotificationConfig(faces = true)

        assertTrue(facesOnly.classNotifications)
        assertFalse(facesOnly.objectClassNotifications)
        assertEquals(
            listOf(MlNotificationConfig.FACE_LABEL),
            facesOnly.notificationLabels(emptyList(), facePresent = true, minScorePercent = 100),
        )
        assertTrue(
            facesOnly.notificationLabels(emptyList(), facePresent = false, minScorePercent = 0).isEmpty(),
        )
    }
}
