package com.github.digitallyrefined.androidipcamera.helpers

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingStatusTest {
    @Test
    fun `status separates the streaming gate from the active camera`() {
        val json = JSONObject(
            streamingStatusJson(
                streamingEnabled = true,
                live = LiveStatus(
                    cameraActive = false,
                    recording = false,
                    mode = "off",
                    rtspClients = 1,
                ),
                mjpegClients = 2,
                h264Clients = 3,
                audioClients = 4,
            )
        )

        assertTrue(json.getBoolean("streamingEnabled"))
        assertTrue(json.getBoolean("streaming"))
        assertFalse(json.getBoolean("cameraActive"))
        assertFalse(json.getBoolean("recording"))
        assertEquals("off", json.getString("mode"))

        val viewers = json.getJSONObject("viewers")
        assertEquals(2, viewers.getInt("mjpeg"))
        assertEquals(3, viewers.getInt("h264"))
        assertEquals(4, viewers.getInt("audio"))
        assertEquals(1, viewers.getInt("rtsp"))
        assertEquals(10, viewers.getInt("total"))
    }

    @Test
    fun `legacy streaming alias mirrors the gate not the camera`() {
        val json = JSONObject(
            streamingStatusJson(
                streamingEnabled = false,
                live = LiveStatus(
                    cameraActive = true,
                    recording = true,
                    mode = "always_on",
                    rtspClients = 0,
                ),
                mjpegClients = 0,
                h264Clients = 0,
                audioClients = 0,
            )
        )

        assertFalse(json.getBoolean("streamingEnabled"))
        assertFalse(json.getBoolean("streaming"))
        assertTrue(json.getBoolean("cameraActive"))
        assertTrue(json.getBoolean("recording"))
        assertEquals("always_on", json.getString("mode"))
        assertEquals(0, json.getJSONObject("viewers").getInt("total"))
    }

    @Test
    fun `device status nests the record object and health readings`() {
        val record = JSONObject()
            .put("recording", true)
            .put("mode", "motion")

        val status = deviceStatusJson(
            record = record,
            batteryPercent = 82,
            charging = true,
            wifiStrength = -1,
            temperatureC = 41.5,
            focusState = "af=auto locked=false",
            isBatteryOptimizationEnabled = true,
        )

        assertEquals(true, status.getJSONObject("record").getBoolean("recording"))
        assertEquals("motion", status.getJSONObject("record").getString("mode"))
        assertEquals(82, status.getInt("batteryPercent"))
        assertTrue(status.getBoolean("charging"))
        assertEquals(-1, status.getInt("wifiStrength"))
        assertEquals(41.5, status.getDouble("temperatureC"), 0.0)
        assertEquals("af=auto locked=false", status.getString("focusState"))
        assertTrue(status.getBoolean("isBatteryOptimizationEnabled"))
    }

    @Test
    fun `recording status adds the service fields without changing the recorder object`() {
        val recorderStatus = JSONObject()
            .put("recording", false)
            .put("durationMs", 0L)

        val status = recordingStatusJson(
            recorderStatus = recorderStatus,
            mode = "off",
            notifyOnMotion = true,
            recordingScheduleActive = false,
            lastError = null,
        )

        assertEquals(false, status.getBoolean("recording"))
        assertEquals(0L, status.getLong("durationMs"))
        assertEquals("off", status.getString("mode"))
        assertTrue(status.getBoolean("notifyOnMotion"))
        assertFalse(status.getBoolean("recordingScheduleActive"))
        assertTrue(status.isNull("lastError"))
        assertFalse(recorderStatus.has("mode"))
    }
}
