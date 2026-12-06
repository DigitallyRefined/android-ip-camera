package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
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
    fun `empty detections or a high floor suppress`() {
        assertTrue(DetectionClassPolicy.filter(emptyList(), 10).isEmpty())
        assertTrue(DetectionClassPolicy.filter(detections(), 100).isEmpty())
    }
}
