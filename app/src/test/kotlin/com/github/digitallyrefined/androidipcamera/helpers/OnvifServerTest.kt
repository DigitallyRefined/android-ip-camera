package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class OnvifServerTest {
    private val user = "admin"
    private val pass = "secret"
    private var server: OnvifServer? = null

    private fun newServer(
        withCreds: Boolean = true,
        snapshot: (() -> ByteArray?)? = { byteArrayOf(1, 2, 3) },
        credentials: OnvifCredentials =
            if (withCreds) OnvifCredentials.Required(user, pass) else OnvifCredentials.Disabled,
        onLog: (String) -> Unit = {}
    ) = OnvifServer(
        port = 0,
        host = { "192.168.3.194" },
        info = { OnvifDeviceInfo("Google", "Pixel Tablet", "0.14.0", "SER123", "tangorpro", "a1b2c3d4e5f6", "Living Room Tablet") },
        stream = { OnvifStreamInfo("rtsp://192.168.3.194:8554/live", 1920, 1080, 30, 6000) },
        credentials = { credentials },
        snapshot = snapshot,
        onLog = onLog,
        enableDiscovery = false
    ).also { server = it }

    @After fun tearDown() { server?.stop() }

    private fun usernameToken(password: String = pass): String {
        val nonce = ByteArray(16) { it.toByte() }
        val created = "2026-10-19T12:00:00Z"
        val digest = OnvifXml.passwordDigest(nonce, created, password)
        return "<wsse:Security xmlns:wsse=\"${OnvifNs.WSSE}\" xmlns:wsu=\"${OnvifNs.WSU}\"><wsse:UsernameToken>" +
            "<wsse:Username>$user</wsse:Username>" +
            "<wsse:Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest\">$digest</wsse:Password>" +
            "<wsse:Nonce>${OnvifBase64.encode(nonce)}</wsse:Nonce><wsu:Created>$created</wsu:Created>" +
            "</wsse:UsernameToken></wsse:Security>"
    }

    private fun soap(body: String, header: String = usernameToken()) =
        "<s:Envelope xmlns:s=\"${OnvifNs.SOAP}\" xmlns:tds=\"${OnvifNs.TDS}\" xmlns:trt=\"${OnvifNs.TRT}\" xmlns:tr2=\"${OnvifNs.TR2}\" " +
            "xmlns:tev=\"${OnvifNs.TEV}\" xmlns:wsnt=\"${OnvifNs.WSNT}\" xmlns:tt=\"${OnvifNs.TT}\" xmlns:wsa=\"${OnvifNs.WSA}\">" +
            "<s:Header>$header</s:Header><s:Body>$body</s:Body></s:Envelope>"

    private fun call(s: OnvifServer, body: String, path: String = "/onvif/device_service", header: String = usernameToken()) =
        s.handle("POST", path, emptyMap(), soap(body, header).toByteArray())

    private fun parseOk(r: OnvifServer.HttpResponse) = OnvifXml.parse(r.text).also {
        assertEquals(r.text, 200, r.status)
        assertNotNull("response must be well-formed XML: ${r.text}", it)
    }!!

    @Test fun `password digest matches the WS-Security spec example`() {
        // Example from the WS-Security UsernameToken profile style: deterministic inputs.
        val nonce = OnvifBase64.decode("LKqI6G/AikKCQrN0zqZFlg==")!!
        val d = OnvifXml.passwordDigest(nonce, "2010-09-16T07:50:45Z", "userpassword")
        assertEquals("tuOSpGlFlIXsozq4HFNeeGeFLEI=", d)
    }

    @Test fun `base64 round trips`() {
        for (n in 0..20) {
            val b = ByteArray(n) { (it * 37).toByte() }
            assertTrue(b.contentEquals(OnvifBase64.decode(OnvifBase64.encode(b))))
        }
        assertEquals("aGVsbG8=", OnvifBase64.encode("hello".toByteArray()))
    }

    @Test fun `durations and datetimes parse`() {
        assertEquals(60_000L, OnvifXml.parseDuration("PT60S"))
        assertEquals(600_000L, OnvifXml.parseDuration("PT10M"))
        assertEquals(500L, OnvifXml.parseDuration("PT0.5S"))
        assertEquals(86_400_000L + 3_600_000L, OnvifXml.parseDuration("P1DT1H"))
        assertEquals(0L, OnvifXml.parseDateTime("1970-01-01T00:00:00Z"))
        assertEquals(1500L, OnvifXml.parseDateTime("1970-01-01T00:00:01.5Z"))
        assertEquals(-3_600_000L, OnvifXml.parseDateTime("1970-01-01T00:00:00+01:00"))
    }

    @Test fun `username token digest and text are verified, wrong password rejected`() {
        val s = newServer()
        assertEquals(200, call(s, "<tds:GetDeviceInformation/>").status)
        val bad = call(s, "<tds:GetDeviceInformation/>", header = usernameToken("nope"))
        assertEquals(400, bad.status)
        assertTrue(bad.text.contains("ter:NotAuthorized"))
        val text = "<wsse:Security xmlns:wsse=\"${OnvifNs.WSSE}\"><wsse:UsernameToken><wsse:Username>$user</wsse:Username>" +
            "<wsse:Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordText\">$pass</wsse:Password></wsse:UsernameToken></wsse:Security>"
        assertEquals(200, call(s, "<tds:GetDeviceInformation/>", header = text).status)
    }

    /** A UsernameToken with no Type attribute, which the spec says means PasswordText. */
    private fun untypedToken(password: String, nonce: ByteArray? = null, created: String? = null): String {
        val nonceXml = nonce?.let { "<wsse:Nonce>${OnvifBase64.encode(it)}</wsse:Nonce>" }.orEmpty()
        val createdXml = created?.let { "<wsu:Created>$it</wsu:Created>" }.orEmpty()
        return "<wsse:Security xmlns:wsse=\"${OnvifNs.WSSE}\" xmlns:wsu=\"${OnvifNs.WSU}\"><wsse:UsernameToken>" +
            "<wsse:Username>$user</wsse:Username><wsse:Password>$password</wsse:Password>$nonceXml$createdXml" +
            "</wsse:UsernameToken></wsse:Security>"
    }

    @Test fun `an untyped password is read as text, as the spec requires`() {
        val s = newServer()
        assertEquals(200, call(s, "<tds:GetDeviceInformation/>", header = untypedToken(pass)).status)
        assertEquals(400, call(s, "<tds:GetDeviceInformation/>", header = untypedToken("wrong")).status)
    }

    @Test fun `an untyped password carrying a nonce and created is read as a digest`() {
        val s = newServer()
        val nonce = ByteArray(16) { (it * 7).toByte() }
        val created = "2026-10-19T12:00:00Z"
        val digest = OnvifXml.passwordDigest(nonce, created, pass)
        assertEquals(200, call(s, "<tds:GetDeviceInformation/>", header = untypedToken(digest, nonce, created)).status)
        val wrong = OnvifXml.passwordDigest(nonce, created, "wrong")
        assertEquals(400, call(s, "<tds:GetDeviceInformation/>", header = untypedToken(wrong, nonce, created)).status)
    }

    @Test fun `an untyped password carrying only a nonce is read as text`() {
        val s = newServer()
        val nonce = ByteArray(16) { (it * 7).toByte() }
        assertEquals(200, call(s, "<tds:GetDeviceInformation/>", header = untypedToken(pass, nonce = nonce)).status)
        assertEquals(400, call(s, "<tds:GetDeviceInformation/>", header = untypedToken("wrong", nonce = nonce)).status)
    }

    @Test fun `an untyped password carrying only a created is read as text`() {
        val s = newServer()
        assertEquals(
            200,
            call(s, "<tds:GetDeviceInformation/>", header = untypedToken(pass, created = "2026-10-19T12:00:00Z")).status,
        )
        assertEquals(
            400,
            call(s, "<tds:GetDeviceInformation/>", header = untypedToken("wrong", created = "2026-10-19T12:00:00Z")).status,
        )
    }

    @Test fun `a digest token without its nonce is rejected`() {
        val s = newServer()
        val header = "<wsse:Security xmlns:wsse=\"${OnvifNs.WSSE}\"><wsse:UsernameToken>" +
            "<wsse:Username>$user</wsse:Username>" +
            "<wsse:Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest\">$pass</wsse:Password>" +
            "</wsse:UsernameToken></wsse:Security>"
        assertEquals(400, call(s, "<tds:GetDeviceInformation/>", header = header).status)
    }

    @Test fun `missing credentials gives 401 with digest challenge, but date and time is open`() {
        val s = newServer()
        val r = call(s, "<tds:GetDeviceInformation/>", header = "")
        assertEquals(401, r.status)
        assertTrue(r.headers.any { it.first == "WWW-Authenticate" && it.second.startsWith("Digest") })
        val dt = parseOk(call(s, "<tds:GetSystemDateAndTime/>", header = ""))
        assertNotNull(OnvifXml.find(dt.documentElement, "UTCDateTime"))
        assertEquals(200, call(s, "<tds:GetCapabilities><tds:Category>All</tds:Category></tds:GetCapabilities>", header = "").status)
    }

    @Test fun `an empty digest probe gets an auth challenge instead of a malformed request`() {
        val s = newServer()
        val probe = s.handle("POST", "/onvif/device_service", emptyMap(), ByteArray(0))
        assertEquals(401, probe.status)
        assertTrue(probe.headers.any { it.first == "WWW-Authenticate" && it.second.startsWith("Digest") })
        assertTrue("an empty request must not produce a SOAP fault: ${probe.text}", probe.body.isEmpty())
    }

    @Test fun `an empty probe with credentials not configured is refused`() {
        val s = newServer(credentials = OnvifCredentials.NotConfigured)
        val probe = s.handle("POST", "/onvif/device_service", emptyMap(), ByteArray(0))
        assertEquals(403, probe.status)
        assertTrue(probe.body.isEmpty())
    }

    @Test fun `http digest auth is accepted`() {
        val s = newServer()
        val challenge = call(s, "<tds:GetDeviceInformation/>", header = "").headers.first { it.second.startsWith("Digest") }.second
        val nonce = Regex("nonce=\"([^\"]+)\"").find(challenge)!!.groupValues[1]
        val uri = "/onvif/device_service"
        val ha1 = OnvifXml.md5Hex("$user:AndroidIPCamera:$pass")
        val ha2 = OnvifXml.md5Hex("POST:$uri")
        val resp = OnvifXml.md5Hex("$ha1:$nonce:00000001:abc:auth:$ha2")
        val auth = "Digest username=\"$user\", realm=\"AndroidIPCamera\", nonce=\"$nonce\", uri=\"$uri\", qop=auth, nc=00000001, cnonce=\"abc\", response=\"$resp\""
        val r = s.handle("POST", uri, mapOf("authorization" to auth), soap("<tds:GetDeviceInformation/>", "").toByteArray())
        assertEquals(r.text, 200, r.status)
    }

    @Test fun `device information and network interface carry identity`() {
        val s = newServer()
        val di = parseOk(call(s, "<tds:GetDeviceInformation/>")).documentElement
        assertEquals("Google", OnvifXml.text(di, "Manufacturer"))
        assertEquals("SER123", OnvifXml.text(di, "SerialNumber"))
        val ni = parseOk(call(s, "<tds:GetNetworkInterfaces/>")).documentElement
        assertEquals("a1:b2:c3:d4:e5:f6", OnvifXml.text(ni, "HwAddress"))
        val caps = parseOk(call(s, "<tds:GetCapabilities/>")).documentElement
        assertEquals("true", OnvifXml.text(OnvifXml.find(caps, "Events"), "WSPullPointSupport"))
        assertEquals("true", OnvifXml.text(OnvifXml.find(caps, "Events"), "WSSubscriptionPolicySupport"))
        assertTrue(OnvifXml.text(OnvifXml.find(caps, "Media"), "XAddr")!!.endsWith("/onvif/media_service"))
        val services = parseOk(call(s, "<tds:GetServices><tds:IncludeCapability>true</tds:IncludeCapability></tds:GetServices>")).documentElement
        val serviceNodes = services.getElementsByTagNameNS(OnvifNs.TDS, "Service")
        assertTrue(serviceNodes.length >= 4)
        val eventService = (0 until serviceNodes.length)
            .map { serviceNodes.item(it) as org.w3c.dom.Element }
            .first { OnvifXml.text(it, "Namespace") == OnvifNs.TEV }
        val eventCaps = eventService.getElementsByTagNameNS(OnvifNs.TEV, "Capabilities").item(0) as org.w3c.dom.Element
        assertEquals("true", eventCaps.getAttribute("WSSubscriptionPolicySupport"))
    }

    @Test fun `media profiles and stream uri`() {
        val s = newServer()
        val profiles = parseOk(call(s, "<trt:GetProfiles/>", "/onvif/media_service")).documentElement
        val list = profiles.getElementsByTagNameNS(OnvifNs.TRT, "Profiles")
        assertEquals(2, list.length)
        assertEquals("main", (list.item(0) as org.w3c.dom.Element).getAttribute("token"))
        assertEquals("H264", OnvifXml.text(profiles, "Encoding"))
        assertEquals("1920", OnvifXml.text(OnvifXml.find(profiles, "Resolution"), "Width"))
        assertEquals("vs0", OnvifXml.text(profiles, "SourceToken"))
        val uri = parseOk(call(s, "<trt:GetStreamUri><trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trt:StreamSetup><trt:ProfileToken>sub</trt:ProfileToken></trt:GetStreamUri>", "/onvif/media_service"))
        assertEquals("rtsp://192.168.3.194:8554/live", OnvifXml.text(uri.documentElement, "Uri"))
        val snap = parseOk(call(s, "<trt:GetSnapshotUri><trt:ProfileToken>main</trt:ProfileToken></trt:GetSnapshotUri>", "/onvif/media_service"))
        assertTrue(OnvifXml.text(snap.documentElement, "Uri")!!.endsWith("/onvif/snapshot.jpg"))
        val m2 = parseOk(call(s, "<tr2:GetStreamUri><tr2:Protocol>RTSP</tr2:Protocol><tr2:ProfileToken>main</tr2:ProfileToken></tr2:GetStreamUri>", "/onvif/media2_service"))
        assertEquals("rtsp://192.168.3.194:8554/live", OnvifXml.text(m2.documentElement, "Uri"))
        val m2p = parseOk(call(s, "<tr2:GetProfiles><tr2:Type>All</tr2:Type></tr2:GetProfiles>", "/onvif/media2_service")).documentElement
        assertEquals(2, m2p.getElementsByTagNameNS(OnvifNs.TR2, "Profiles").length)
    }

    @Test fun `unknown action is an ActionNotSupported fault`() {
        val s = newServer()
        val r = call(s, "<tds:SystemReboot/>")
        assertEquals(400, r.status)
        val doc = OnvifXml.parse(r.text)!!
        assertNotNull(OnvifXml.find(doc.documentElement, "Fault"))
        assertTrue(r.text.contains("ter:ActionNotSupported"))
    }

    @Test fun `event properties advertise the object detection topic`() {
        val s = newServer()
        val props = call(s, "<tev:GetEventProperties/>", "/onvif/events_service").text
        assertTrue(props, props.contains("tns1:ObjectDetector"))
        assertTrue(props, props.contains("ObjectType"))
        assertTrue(props, props.contains("tns1:PeopleDetect"))
        assertTrue(props, props.contains("tns1:DogCatDetect"))
        assertTrue(props, props.contains("tns1:VehicleDetect"))
        assertTrue(props, props.contains("tns1:DetectedSound"))
    }

    @Test fun `object detection publishes a pull point message`() {
        val s = newServer()
        val created = parseOk(
            call(
                s,
                "<tev:CreatePullPointSubscription><tev:InitialTerminationTime>PT60S</tev:InitialTerminationTime></tev:CreatePullPointSubscription>",
                "/onvif/events_service",
            ),
        ).documentElement
        val addr = OnvifXml.text(created, "Address")!!
        val path = addr.substringAfter("192.168.3.194:${s.localPort}")
        val pull = "<tev:PullMessages><tev:Timeout>PT1S</tev:Timeout><tev:MessageLimit>10</tev:MessageLimit></tev:PullMessages>"
        // Drain the two initial motion messages.
        call(s, pull, path)
        s.publishObject(listOf("person", "dog"), 82)
        val r = call(s, pull, path)
        assertTrue(r.text, r.text.contains("tns1:RuleEngine/ObjectDetector/ObjectDetected"))
        assertTrue(r.text, r.text.contains("Name=\"ObjectType\" Value=\"person\""))
        assertTrue(r.text, r.text.contains("Name=\"Confidence\" Value=\"82\""))
        assertTrue(r.text, r.text.contains("tns1:RuleEngine/MyRuleDetector/PeopleDetect"))
        assertTrue(r.text, r.text.contains("tns1:RuleEngine/MyRuleDetector/DogCatDetect"))
    }

    @Test fun `sound detection publishes a pull point message`() {
        val s = newServer()
        val created = parseOk(
            call(
                s,
                "<tev:CreatePullPointSubscription><tev:InitialTerminationTime>PT60S</tev:InitialTerminationTime></tev:CreatePullPointSubscription>",
                "/onvif/events_service",
            ),
        ).documentElement
        val addr = OnvifXml.text(created, "Address")!!
        val path = addr.substringAfter("192.168.3.194:${s.localPort}")
        val pull = "<tev:PullMessages><tev:Timeout>PT1S</tev:Timeout><tev:MessageLimit>10</tev:MessageLimit></tev:PullMessages>"
        call(s, pull, path)
        s.publishSound("Smoke detector, smoke alarm", 87, 64)
        val r = call(s, pull, path)
        assertTrue(r.text, r.text.contains("tns1:RuleEngine/SoundDetector/SoundDetected"))
        assertTrue(r.text, r.text.contains("Name=\"SoundType\" Value=\"Smoke detector, smoke alarm\""))
        assertTrue(r.text, r.text.contains("Name=\"Confidence\" Value=\"87\""))
        assertTrue(r.text, r.text.contains("tns1:AudioAnalytics/Audio/DetectedSound"))
        assertTrue(r.text, r.text.contains("Name=\"IsSound\" Value=\"true\""))
    }

    @Test fun `pull point flow delivers initial state then motion`() {
        val s = newServer()
        val created = parseOk(call(s, "<tev:CreatePullPointSubscription><tev:InitialTerminationTime>PT60S</tev:InitialTerminationTime></tev:CreatePullPointSubscription>", "/onvif/events_service")).documentElement
        val addr = OnvifXml.text(created, "Address")!!
        val path = addr.substringAfter("192.168.3.194:${s.localPort}")
        assertTrue(path.startsWith("/onvif/pullpoint/"))

        val pull = "<tev:PullMessages><tev:Timeout>PT2S</tev:Timeout><tev:MessageLimit>10</tev:MessageLimit></tev:PullMessages>"
        val first = parseOk(call(s, pull, path)).documentElement
        val init = first.getElementsByTagNameNS(OnvifNs.WSNT, "NotificationMessage")
        assertEquals(2, init.length)
        assertTrue(first.textContent.contains("tns1:RuleEngine/CellMotionDetector/Motion"))
        assertTrue(OnvifXml.parse(call(s, "<tev:GetEventProperties/>", "/onvif/events_service").text) != null)

        // Long-poll: motion arrives while PullMessages is waiting.
        Thread { Thread.sleep(200); s.setMotion(true) }.start()
        val t0 = System.currentTimeMillis()
        val r = call(s, "<tev:PullMessages><tev:Timeout>PT5S</tev:Timeout><tev:MessageLimit>10</tev:MessageLimit></tev:PullMessages>", path)
        assertTrue("should return as soon as motion is published", System.currentTimeMillis() - t0 < 4000)
        val doc = parseOk(r).documentElement
        val items = doc.getElementsByTagNameNS(OnvifNs.TT, "SimpleItem")
        val isMotion = (0 until items.length).map { items.item(it) as org.w3c.dom.Element }.first { it.getAttribute("Name") == "IsMotion" }
        assertEquals("true", isMotion.getAttribute("Value"))
        assertTrue(r.text.contains("PropertyOperation=\"Changed\""))
        assertTrue(r.text.contains("tns1:VideoSource/MotionAlarm"))

        // Sync point re-sends current state; renew + unsubscribe work.
        assertEquals(200, call(s, "<tev:SetSynchronizationPoint/>", path).status)
        assertTrue(call(s, pull, path).text.contains("Initialized"))
        assertEquals(200, call(s, "<wsnt:Renew><wsnt:TerminationTime>PT120S</wsnt:TerminationTime></wsnt:Renew>", path).status)
        assertEquals(200, call(s, "<wsnt:Unsubscribe/>", path).status)
        assertEquals(400, call(s, pull, path).status)
    }

    @Test fun `wsnt subscribe pushes motion notifications to the consumer`() {
        val sink = NotifySink()
        try {
            val s = newServer()
            val consumer = sink.url
            val msgId = "urn:uuid:73c355d2-3148-257b-69cd-684756b7f12e"
            val replyTo = "http://www.w3.org/2005/08/addressing/anonymous"
            val r = call(
                s,
                "<wsnt:Subscribe><wsnt:ConsumerReference><wsa:Address>$consumer</wsa:Address></wsnt:ConsumerReference>" +
                    "<wsnt:InitialTerminationTime>PT60S</wsnt:InitialTerminationTime></wsnt:Subscribe>",
                "/onvif/events_service",
                header = usernameToken() +
                    "<wsa:MessageID>$msgId</wsa:MessageID>" +
                    "<wsa:ReplyTo><wsa:Address>$replyTo</wsa:Address></wsa:ReplyTo>"
            )
            val response = parseOk(r)
            assertEquals(
                "http://docs.oasis-open.org/wsn/bw-2/NotificationProducer/SubscribeResponse",
                OnvifXml.text(response.documentElement, "Action")
            )
            // Match the reference camera: echo the request MessageID and reply to its ReplyTo.
            assertEquals(msgId, OnvifXml.text(response.documentElement, "MessageID"))
            assertEquals(replyTo, OnvifXml.text(response.documentElement, "To"))
            val address = OnvifXml.text(response.documentElement, "Address")!!
            assertTrue(address, address.contains("/onvif/subscription/"))
            assertNotNull(OnvifXml.text(response.documentElement, "TerminationTime"))

            // The producer seeds the consumer with the current state after Subscribe, one
            // topic per POST like the reference cameras.
            val initial = sink.poll(5, TimeUnit.SECONDS)
            assertNotNull("initial notification must be pushed", initial)
            assertTrue(initial!!.contains("<wsnt:Notify>"))
            assertTrue(initial.contains("Initialized"))
            assertTrue(initial.contains("tns1:RuleEngine/CellMotionDetector/Motion"))
            assertTrue(initial.contains("http://docs.oasis-open.org/wsn/bw-2/NotificationConsumer/Notify"))
            assertFalse(initial.contains("tns1:VideoSource/MotionAlarm"))
            val initialAlarm = sink.poll(5, TimeUnit.SECONDS)
            assertNotNull("each topic gets its own Notify POST", initialAlarm)
            assertTrue(initialAlarm!!.contains("tns1:VideoSource/MotionAlarm"))

            // Motion changes are pushed as wsnt:Notify to the ConsumerReference.
            s.setMotion(true)
            val changed = sink.poll(5, TimeUnit.SECONDS)
            assertNotNull("motion notification must be pushed", changed)
            assertTrue(changed!!.contains("PropertyOperation=\"Changed\""))
            assertTrue(changed.contains("Name=\"IsMotion\" Value=\"true\""))
            assertTrue(changed.contains("<wsa:To>$consumer</wsa:To>"))
            val changedAlarm = sink.poll(5, TimeUnit.SECONDS)
            assertNotNull(changedAlarm)
            assertTrue(changedAlarm!!.contains("tns1:VideoSource/MotionAlarm"))
            assertTrue(changedAlarm.contains("Name=\"State\" Value=\"true\""))

            // Renew and Unsubscribe address the returned SubscriptionReference.
            val path = address.substringAfter("192.168.3.194:${s.localPort}")
            assertEquals(200, call(s, "<wsnt:Renew><wsnt:TerminationTime>PT120S</wsnt:TerminationTime></wsnt:Renew>", path).status)
            assertEquals(200, call(s, "<wsnt:Unsubscribe/>", path).status)
            s.setMotion(false)
            assertNull("unsubscribed consumers get no more notifications", sink.poll(500, TimeUnit.MILLISECONDS))
        } finally {
            sink.close()
        }
    }

    @Test fun `wsnt subscribe rejects an invalid consumer address`() {
        val s = newServer()
        val r = call(s, "<wsnt:Subscribe><wsnt:ConsumerReference><wsa:Address>not-a-url</wsa:Address></wsnt:ConsumerReference></wsnt:Subscribe>", "/onvif/events_service")
        assertEquals(400, r.status)
        assertTrue(r.text.contains("ter:InvalidArgVal"))
    }

    @Test fun `authentication disabled means open access`() {
        val s = newServer(withCreds = false)
        assertEquals(200, call(s, "<trt:GetProfiles/>", "/onvif/media_service", header = "").status)
    }

    private fun requestHead(extra: String) =
        "POST /onvif/device_service HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
            "Content-Type: application/soap+xml\r\n" + extra + "\r\n"

    private fun plainRequest(body: ByteArray) =
        requestHead("Content-Length: ${body.size}\r\n").toByteArray() + body

    /** The same envelope split into small chunks, as a client that streams its body sends it. */
    private fun chunkedRequest(body: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(requestHead("Transfer-Encoding: chunked\r\n").toByteArray())
        var i = 0
        while (i < body.size) {
            val n = minOf(64, body.size - i)
            out.write("${n.toString(16)}\r\n".toByteArray())
            out.write(body, i, n)
            out.write("\r\n".toByteArray())
            i += n
        }
        out.write("0\r\n\r\n".toByteArray())
        return out.toByteArray()
    }

    private fun line(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun readResponse(input: InputStream): Pair<String, String> {
        val status = line(input)
        var length = 0
        while (true) {
            val header = line(input)
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true)) {
                length = header.substringAfter(':').trim().toInt()
            }
        }
        val body = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(body, off, length - off)
            if (n < 0) break
            off += n
        }
        return status to String(body, Charsets.UTF_8)
    }

    @Test fun `a chunked request is read and leaves the connection in frame`() {
        val s = newServer(withCreds = false)
        s.start()
        val envelope = soap("<tds:GetDeviceInformation/>", "").toByteArray()
        java.net.Socket("127.0.0.1", s.localPort).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val input = BufferedInputStream(sock.getInputStream())

            out.write(chunkedRequest(envelope)); out.flush()
            val first = readResponse(input)
            assertEquals("HTTP/1.1 200 OK", first.first)
            assertTrue(first.second.contains("Pixel Tablet"))

            // The chunk framing must be fully consumed, or this is parsed from the wrong offset.
            out.write(plainRequest(envelope)); out.flush()
            val second = readResponse(input)
            assertEquals("HTTP/1.1 200 OK", second.first)
            assertTrue(second.second.contains("Pixel Tablet"))
        }
    }

    @Test fun `expect 100-continue is answered before the body arrives`() {
        val s = newServer(withCreds = false)
        s.start()
        val envelope = soap("<tds:GetDeviceInformation/>", "").toByteArray()
        java.net.Socket("127.0.0.1", s.localPort).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val input = BufferedInputStream(sock.getInputStream())

            out.write(requestHead("Content-Length: ${envelope.size}\r\nExpect: 100-continue\r\n").toByteArray())
            out.flush()
            assertEquals("HTTP/1.1 100 Continue", line(input))
            assertEquals("", line(input))

            out.write(envelope); out.flush()
            val response = readResponse(input)
            assertEquals("HTTP/1.1 200 OK", response.first)
            assertTrue(response.second.contains("Pixel Tablet"))
        }
    }

    /** Reads until the peer closes; a reset is just as good a rejection as a clean EOF. */
    private fun assertClosedOrReset(input: InputStream) {
        val result = runCatching { input.read() }
        val error = result.exceptionOrNull()
        // A timeout means the server was still waiting for data, i.e. it did not reject anything.
        assertFalse("timed out waiting for the server to close the connection", error is java.net.SocketTimeoutException)
        assertTrue(
            "expected the connection to be closed, got ${result.getOrNull()}",
            error != null || result.getOrNull() == -1
        )
    }

    @Test fun `an absurd chunk size is rejected before allocating it`() {
        val s = newServer(withCreds = false)
        s.start()
        java.net.Socket("127.0.0.1", s.localPort).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val input = BufferedInputStream(sock.getInputStream())
            // 0x7fffffff is a positive Int but far beyond MAX_BODY; Int arithmetic would overflow.
            out.write((requestHead("Transfer-Encoding: chunked\r\n") + "7fffffff\r\n").toByteArray())
            out.flush()
            assertClosedOrReset(input)
        }
        // Rejecting the request must not take the server down with it.
        val envelope = soap("<tds:GetDeviceInformation/>", "").toByteArray()
        java.net.Socket("127.0.0.1", s.localPort).use { sock ->
            sock.soTimeout = 5_000
            sock.getOutputStream().also { it.write(plainRequest(envelope)); it.flush() }
            val response = readResponse(BufferedInputStream(sock.getInputStream()))
            assertEquals("HTTP/1.1 200 OK", response.first)
        }
    }

    @Test fun `an oversized trailer section is rejected`() {
        val s = newServer(withCreds = false)
        s.start()
        val envelope = soap("<tds:GetDeviceInformation/>", "").toByteArray()
        java.net.Socket("127.0.0.1", s.localPort).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val input = BufferedInputStream(sock.getInputStream())
            val request = java.io.ByteArrayOutputStream()
            request.write(requestHead("Transfer-Encoding: chunked\r\n").toByteArray())
            request.write("${envelope.size.toString(16)}\r\n".toByteArray())
            request.write(envelope)
            request.write("\r\n0\r\n".toByteArray())
            repeat(32) { request.write(("X-Pad: " + "a".repeat(1_000) + "\r\n").toByteArray()) }
            request.write("\r\n".toByteArray())
            // The server may reset while we are still writing the trailers.
            try { out.write(request.toByteArray()); out.flush() } catch (_: java.io.IOException) {}
            assertClosedOrReset(input)
        }
    }

    @Test fun `the advertised host comes from the interface a request arrived on`() {
        assertEquals("192.168.3.194", OnvifServer.advertisedHost(InetAddress.getByName("192.168.3.194")))
        // Nothing routable to learn from these, so the configured address stays in use.
        assertNull(OnvifServer.advertisedHost(InetAddress.getByName("127.0.0.1")))
        assertNull(OnvifServer.advertisedHost(InetAddress.getByName("0.0.0.0")))
        assertNull(OnvifServer.advertisedHost(InetAddress.getByName("::1")))
        assertNull(OnvifServer.advertisedHost(null))
    }

    @Test fun `replacing the host leaves the rest of the stream URL alone`() {
        assertEquals("rtsp://10.0.0.5:8554/live", OnvifServer.replaceHost("rtsp://192.168.3.194:8554/live", "10.0.0.5"))
        assertEquals("rtsps://10.0.0.5:8554/live/sub", OnvifServer.replaceHost("rtsps://192.168.3.194:8554/live/sub", "10.0.0.5"))
        assertEquals("http://10.0.0.5:8000/onvif/snapshot.jpg", OnvifServer.replaceHost("http://1.2.3.4:8000/onvif/snapshot.jpg", "10.0.0.5"))
        assertEquals("not a url", OnvifServer.replaceHost("not a url", "10.0.0.5"))
    }

    @Test fun `credentials configured but unusable refuses instead of serving openly`() {
        val s = newServer(credentials = OnvifCredentials.NotConfigured)
        val r = call(s, "<tds:GetDeviceInformation/>", header = "")
        assertEquals(403, r.status)
        assertTrue(r.text.contains("ter:NotAuthorized"))
        // A correct-looking token must not open it either: there is nothing valid to match.
        assertEquals(403, call(s, "<tds:GetDeviceInformation/>").status)
        assertEquals(403, s.handle("GET", "/onvif/snapshot.jpg", emptyMap(), ByteArray(0)).status)
    }

    @Test fun `rejection warning is logged for the first request and then throttled`() {
        val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val s = newServer(credentials = OnvifCredentials.NotConfigured, onLog = { logs += it })
        repeat(3) { assertEquals(403, call(s, "<tds:GetDeviceInformation/>", header = "").status) }
        assertEquals(403, s.handle("GET", "/onvif/snapshot.jpg", emptyMap(), ByteArray(0)).status)
        assertEquals(1, logs.count { it.startsWith("SECURITY: ONVIF request rejected") })
    }

    @Test fun `a blank stored username or password counts as not configured`() {
        val blankUser = newServer(credentials = OnvifCredentials.Required("", pass))
        assertEquals(403, call(blankUser, "<tds:GetDeviceInformation/>", header = "").status)
        blankUser.stop()
        val blankPass = newServer(credentials = OnvifCredentials.Required(user, ""))
        assertEquals(403, call(blankPass, "<tds:GetDeviceInformation/>", header = "").status)
    }

    @Test fun `http server serves SOAP and snapshot over sockets`() {
        val s = newServer(withCreds = false, snapshot = { byteArrayOf(9, 8, 7) })
        s.start()
        val c = URL("http://127.0.0.1:${s.localPort}/onvif/device_service").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/soap+xml")
        c.outputStream.use { it.write(soap("<tds:GetDeviceInformation/>", "").toByteArray()) }
        assertEquals(200, c.responseCode)
        assertTrue(c.inputStream.readBytes().toString(Charsets.UTF_8).contains("Pixel Tablet"))
        val snap = URL("http://127.0.0.1:${s.localPort}/onvif/snapshot.jpg").openConnection() as HttpURLConnection
        assertEquals(200, snap.responseCode)
        assertEquals("image/jpeg", snap.contentType)
        assertTrue(byteArrayOf(9, 8, 7).contentEquals(snap.inputStream.readBytes()))
    }

    @Test fun `HEAD snapshot resolves the same representation as GET`() {
        val s = newServer(withCreds = false, snapshot = { byteArrayOf(4, 5) })
        val r = s.handle("HEAD", "/onvif/snapshot.jpg", emptyMap(), ByteArray(0))
        assertEquals(200, r.status)
        assertEquals(2, r.body.size)
    }

    @Test fun `HEAD on snapshot reports the GET content length without a body`() {
        val s = newServer(withCreds = false, snapshot = { byteArrayOf(9, 8, 7) })
        s.start()
        val head = URL("http://127.0.0.1:${s.localPort}/onvif/snapshot.jpg").openConnection() as HttpURLConnection
        head.requestMethod = "HEAD"
        assertEquals(200, head.responseCode)
        assertEquals("image/jpeg", head.contentType)
        assertEquals(3, head.contentLength)
        assertEquals(0, head.inputStream.readBytes().size)
    }

    @Test fun `HEAD on snapshot mirrors the error body length`() {
        val s = newServer(withCreds = false, snapshot = { null })
        s.start()
        val head = URL("http://127.0.0.1:${s.localPort}/onvif/snapshot.jpg").openConnection() as HttpURLConnection
        head.requestMethod = "HEAD"
        assertEquals(503, head.responseCode)
        assertEquals("No snapshot available".length, head.contentLength)
        assertEquals(0, head.errorStream?.readBytes()?.size ?: 0)
    }

    // ---------------- WS-Discovery ----------------

    private val discovery = OnvifDiscovery(
        endpointUuid = { OnvifDiscovery.uuidFor("a1b2c3d4e5f6") },
        xaddr = { "http://192.168.3.194:8000/onvif/device_service" },
        scopes = { OnvifDiscovery.defaultScopes("Living Room Tablet", "Pixel Tablet") }
    )

    private fun probe(types: String?, wsd: String = OnvifDiscovery.WSD_2005, wsa: String = OnvifDiscovery.WSA_2004, id: String = "urn:uuid:${UUID.randomUUID()}") =
        "<?xml version=\"1.0\"?><e:Envelope xmlns:e=\"${OnvifNs.SOAP}\" xmlns:w=\"$wsa\" xmlns:d=\"$wsd\" xmlns:dn=\"${OnvifDiscovery.DN}\" xmlns:tds=\"${OnvifNs.TDS}\">" +
            "<e:Header><w:MessageID>$id</w:MessageID><w:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action>$wsd/Probe</w:Action></e:Header>" +
            "<e:Body><d:Probe>${if (types != null) "<d:Types>$types</d:Types>" else ""}</d:Probe></e:Body></e:Envelope>"

    @Test fun `probe for NetworkVideoTransmitter gets a ProbeMatch with xaddrs and scopes`() {
        val id = "urn:uuid:11111111-2222-3333-4444-555555555555"
        val reply = discovery.buildProbeMatch(probe("dn:NetworkVideoTransmitter", id = id))
        assertNotNull(reply)
        val doc = OnvifXml.parse(reply!!)!!.documentElement
        assertEquals(id, OnvifXml.text(doc, "RelatesTo"))
        assertEquals("http://192.168.3.194:8000/onvif/device_service", OnvifXml.text(doc, "XAddrs"))
        assertTrue(OnvifXml.text(doc, "Scopes")!!.contains("onvif://www.onvif.org/Profile/Streaming"))
        assertTrue(OnvifXml.text(doc, "Scopes")!!.contains("onvif://www.onvif.org/Profile/S"))
        assertFalse(OnvifXml.text(doc, "Scopes")!!.contains("onvif://www.onvif.org/Profile/T"))
        assertTrue(OnvifXml.text(doc, "Scopes")!!.contains("onvif://www.onvif.org/name/Living%20Room%20Tablet"))
        assertTrue(OnvifXml.text(doc, "Types")!!.contains("NetworkVideoTransmitter"))
        assertEquals(OnvifDiscovery.WSD_2005, OnvifXml.find(doc, "ProbeMatches")!!.namespaceURI)
    }

    @Test fun `probe variants`() {
        assertNotNull(discovery.buildProbeMatch(probe(null)))
        assertNotNull(discovery.buildProbeMatch(probe("tds:Device")))
        assertNull(discovery.buildProbeMatch(probe("tdn:Printer")))
        assertNull(discovery.buildProbeMatch("not xml"))
        val r2009 = discovery.buildProbeMatch(probe("dn:NetworkVideoTransmitter", OnvifDiscovery.WSD_2009, OnvifDiscovery.WSA_2005))!!
        assertEquals(OnvifDiscovery.WSD_2009, OnvifXml.find(OnvifXml.parse(r2009)!!.documentElement, "ProbeMatches")!!.namespaceURI)
        assertFalse(discovery.buildAnnounce(false).isEmpty())
        assertNotNull(OnvifXml.parse(discovery.buildAnnounce(true)))
    }

    /**
     * Minimal plain-HTTP sink for outbound `wsnt:Notify` POSTs. Android's unit-test
     * bootclasspath has no `com.sun.net.httpserver`, so a raw ServerSocket is used.
     */
    private class NotifySink : AutoCloseable {
        private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        private val bodies = LinkedBlockingQueue<String>()
        val url = "http://127.0.0.1:${server.localPort}/callback"

        init {
            Thread({
                while (!server.isClosed) {
                    val sock = try { server.accept() } catch (_: Exception) { break }
                    try {
                        sock.soTimeout = 5_000
                        val input = BufferedInputStream(sock.getInputStream())
                        readLine(input) // request line
                        var length = 0
                        while (true) {
                            val line = readLine(input) ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", true)) {
                                length = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        val body = ByteArray(length)
                        var off = 0
                        while (off < length) {
                            val n = input.read(body, off, length - off)
                            if (n < 0) break
                            off += n
                        }
                        bodies += body.copyOf(off).toString(Charsets.UTF_8)
                        sock.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            flush()
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { sock.close() } catch (_: Exception) {}
                    }
                }
            }, "test-notify-sink").apply { isDaemon = true; start() }
        }

        fun poll(timeout: Long, unit: TimeUnit): String? = bodies.poll(timeout, unit)

        override fun close() {
            try { server.close() } catch (_: Exception) {}
        }

        private fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                if (c == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(c.toChar())
            }
        }
    }
}
