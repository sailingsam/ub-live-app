package com.uniqueboutique.live

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder

class LogicTest {

  // ---------------------------------------------------------------- addresses

  @Test fun buildsFromServerAndKey() {
    assertEquals("rtmps://a.rtmps.youtube.com:443/live2/abcd-1234",
      Endpoints.build("rtmps://a.rtmps.youtube.com:443/live2/", "abcd-1234"))
    assertEquals("rtmp://a.rtmp.youtube.com/live2/abcd-1234",
      Endpoints.build("rtmp://a.rtmp.youtube.com/live2", "abcd-1234"))
  }

  @Test fun removesPasteJunk() {
    assertEquals("rtmps://live-api-s.facebook.com:443/rtmp/FB-123-0-Abc?s_bl=1&a=xyz",
      Endpoints.build(" rtmps://live-api-s.facebook.com:443/rtmp/ \n", "  FB-123-0-Abc?s_bl=1&a=xyz\n​"))
    assertEquals("rtmp://h/app/ab", Endpoints.build("rtmp://h/app/", "a b"))
  }

  @Test fun keyBoxAcceptsWholeAddress() {
    assertEquals("rtmps://x.example.com:443/rtmp/KEY1",
      Endpoints.build("rtmps://ignored/app/", "rtmps://x.example.com:443/rtmp/KEY1"))
  }

  @Test fun refusesWhatCanNotWork() {
    assertNull(Endpoints.build("rtmps://h/app/", ""))
    assertNull(Endpoints.build("rtmps://h/app/", "   "))
    assertNull(Endpoints.build("https://h/app/", "key"))
    assertNull(Endpoints.build("", "key"))
    assertNull(Endpoints.build(null, null))
    assertNull(Endpoints.build("rtmp://h/", "key"))            // no app name
    assertNull(Endpoints.build("x", "rtmp://hostonly"))
    assertNull(Endpoints.build("x", "rtmp://h:port/app/key"))
    assertFalse(Endpoints.isValid("rtmp:///app/key"))
    assertTrue(Endpoints.isValid("rtmp://10.0.2.2:1935/live/fb"))
  }

  @Test fun noDoubleSlash() {
    assertEquals("rtmp://h/app/key", Endpoints.build("rtmp://h/app///", "/key"))
  }

  @Test fun masksKeys() {
    assertEquals("", Endpoints.mask(""))
    assertEquals("••••", Endpoints.mask("short"))
    assertEquals("abcd••••wxyz", Endpoints.mask("abcd-0000-1111-wxyz"))
  }

  @Test fun everyPlatformDefaultIsUsable() {
    for (p in Platform.entries) {
      assertTrue(p.name, Endpoints.build(p.defaultUrl, "somekey") != null)
      assertTrue(p.name, p.defaultUrl.startsWith("rtmps://"))
    }
    assertEquals(Platform.YOUTUBE, Platform.byId("yt"))
    assertNull(Platform.byId("nope"))
    assertEquals(Quality.AUTO, Quality.byId(null))
    assertEquals(Quality.NORMAL, Quality.byId("normal"))
    // Auto: as sharp as High at best, as light as Normal at worst
    assertEquals(Quality.HIGH.videoBitrate, Quality.AUTO.videoBitrate)
    assertEquals(Quality.NORMAL.minBitrate, Quality.AUTO.minBitrate)
    assertEquals(Quality.LOW, Quality.byId("low"))
    for (q in Quality.entries) assertTrue(q.minBitrate in 1 until q.videoBitrate)
  }

  @Test fun tellsInternetProblemFromWrongKey() {
    // real messages seen while testing
    assertTrue(Endpoints.isNetworkProblem("Error configure stream, failed to connect to 10.0.2.2/10.0.2.2 (port 1935) from /10.0.2.16 (port 43024) after 5000ms: isConnected failed: ECONNREFUSED (Connection refused)"))
    assertTrue(Endpoints.isNetworkProblem("Error send packet, Broken pipe"))
    assertTrue(Endpoints.isNetworkProblem("Error configure stream, Unable to resolve host \"a.rtmps.youtube.com\": No address associated with hostname"))
    assertFalse(Endpoints.isNetworkProblem("onStatus: NetStream.Publish.Failed"))   // Facebook, wrong key
    assertFalse(Endpoints.isNetworkProblem("Error configure stream, End of stream")) // YouTube, wrong key
    assertFalse(Endpoints.isNetworkProblem(""))
    assertFalse(Endpoints.isNetworkProblem(null))
  }

  // ---------------------------------------------------------------- slow internet

  @Test fun bitrateGoesDownOnSlowInternetAndStopsAtFloor() {
    val p = BitratePolicy(1_500_000, 450_000)
    p.reset(0)
    assertNull(p.onCongestion(80f, 1000))            // too soon after start
    assertEquals(1_125_000, p.onCongestion(80f, 2000))
    assertNull(p.onCongestion(80f, 3000))            // wait between steps
    assertEquals(843_750, p.onCongestion(80f, 4000))
    var t = 4000L
    repeat(10) { t += 2000; p.onCongestion(90f, t) }
    assertEquals(450_000, p.bitrate)                 // never below the floor
    assertNull(p.onCongestion(90f, t + 2000))
  }

  @Test fun bitrateComesBackSlowlyWhenInternetIsGood() {
    val p = BitratePolicy(1_500_000, 450_000)
    p.reset(0)
    p.onCongestion(80f, 2000)
    p.onCongestion(80f, 4000)
    assertEquals(843_750, p.bitrate)
    assertNull(p.onCongestion(0f, 5000))             // calm just started
    assertNull(p.onCongestion(0f, 12000))            // 7 s calm: not yet
    assertEquals(970_312, p.onCongestion(0f, 13000))
    assertNull(p.onCongestion(0f, 14000))
    assertNull(p.onCongestion(10f, 20000))           // middle zone: hold and restart the calm clock
    assertNull(p.onCongestion(0f, 21000))
    assertNull(p.onCongestion(0f, 28000))
    assertEquals(1_115_858, p.onCongestion(0f, 29000))
    var t = 29000L
    repeat(10) { t += 9000; p.onCongestion(0f, t) }
    assertEquals(1_500_000, p.bitrate)               // never above what was chosen
    assertNull(p.onCongestion(0f, t + 9000))
  }

  @Test fun bitrateStaysWhenInternetIsFine() {
    val p = BitratePolicy(2_500_000, 750_000)
    p.reset(0)
    for (t in 1000L..60000L step 1000) assertNull(p.onCongestion(1f, t))
    assertEquals(2_500_000, p.bitrate)
  }

  // ---------------------------------------------------------------- instagram

  private val igKey = "17912345678901234?s_bl=1&s_fbp=del3-1&s_ow=20&s_prp=sin6-1&s_sw=0&s_tids=1&s_vt=ig&a=AbCdEfGh12345"

  @Test fun instagramKeyExpires() {
    val life = Prefs.INSTAGRAM_KEY_LIFE_MS
    val t = 1_800_000_000_000L
    assertFalse(Prefs.isOlderThan(t, t, life))
    assertFalse(Prefs.isOlderThan(t, t + life, life))
    assertTrue(Prefs.isOlderThan(t, t + life + 1, life))
    assertTrue(Prefs.isOlderThan(0, t, life))                 // never saved
    assertTrue(Prefs.isOlderThan(t + 3_600_000, t, life))     // phone clock was set back
    assertFalse(Prefs.isOlderThan(t + 5_000, t, life))        // tiny clock wobble is fine
  }

  @Test fun recognisesInstagramKey() {
    assertTrue(Endpoints.looksLikeInstagramKey(igKey))
    assertTrue(Endpoints.looksLikeInstagramKey(" $igKey\n"))
    assertFalse(Endpoints.looksLikeInstagramKey("hello"))
    assertFalse(Endpoints.looksLikeInstagramKey("abcd-efgh-ijkl-mnop-qrst"))
    assertFalse(Endpoints.looksLikeInstagramKey("https://www.instagram.com/p/123456789?s_x=1&a=b"))
    assertFalse(Endpoints.looksLikeInstagramKey("rtmps://edge-chat.instagram.com:443/rtmp/$igKey"))
    assertFalse(Endpoints.looksLikeInstagramKey(null))
  }

  @Test fun takesKeyOutOfClipboardText() {
    assertEquals(igKey, InstaActivity.extractKey(igKey))
    assertEquals(igKey, InstaActivity.extractKey("rtmps://edge-chat.instagram.com:443/rtmp/$igKey"))
    assertEquals("", InstaActivity.extractKey("some random copied text"))
    assertEquals("", InstaActivity.extractKey(null))
    assertEquals("", InstaActivity.extractKey("rtmps://edge-chat.instagram.com:443/rtmp/"))
  }

  @Test fun trustsOnlyInstagramServers() {
    assertTrue(InstaActivity.isTrustedInstagramServer("rtmps://edge-chat.instagram.com:443/rtmp/"))
    assertTrue(InstaActivity.isTrustedInstagramServer("rtmps://live-upload.instagram.com:443/rtmp/"))
    assertFalse(InstaActivity.isTrustedInstagramServer("rtmps://instagram.com.evil.example:443/rtmp/"))
    assertFalse(InstaActivity.isTrustedInstagramServer("rtmps://evilinstagram.com:443/rtmp/"))
    assertFalse(InstaActivity.isTrustedInstagramServer("rtmp://edge-chat.instagram.com/rtmp/"))
    assertFalse(InstaActivity.isTrustedInstagramServer(""))
    assertFalse(InstaActivity.isTrustedInstagramServer(null))
  }

  @Test fun readsPageScanResult() {
    val inner = """{"url":"rtmps://edge-chat.instagram.com:443/rtmp/","key":"$igKey","login":false}"""
    // the way WebView hands it over: a JSON string containing JSON
    val raw = org.json.JSONObject.quote(inner)
    val scan = InstaActivity.parseScan(raw)
    assertEquals(igKey, scan.key)
    assertEquals("rtmps://edge-chat.instagram.com:443/rtmp/", scan.url)
    assertFalse(scan.login)
    assertEquals(igKey, InstaActivity.parseScan(inner).key)
  }

  @Test fun pageScanIgnoresRubbish() {
    assertEquals(InstaActivity.Scan("", "", false), InstaActivity.parseScan(null))
    assertEquals(InstaActivity.Scan("", "", false), InstaActivity.parseScan("null"))
    assertEquals(InstaActivity.Scan("", "", false), InstaActivity.parseScan("not json"))
    val evil = org.json.JSONObject.quote("""{"url":"rtmps://evil.example/rtmp/","key":"password123","login":true}""")
    assertEquals(InstaActivity.Scan("", "", true), InstaActivity.parseScan(evil))
  }

  @Test fun desktopUserAgentKeepsChromeVersion() {
    val ua = InstaActivity.desktopUserAgent(
      "Mozilla/5.0 (Linux; Android 14; Pixel Build/X; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/141.0.7390.55 Mobile Safari/537.36")
    assertTrue(ua.contains("Chrome/141.0.0.0"))
    assertFalse(ua.contains("Mobile"))
    assertFalse(ua.contains("Android"))
    assertTrue(InstaActivity.desktopUserAgent(null).contains("Windows NT"))
  }

  // ---------------------------------------------------------------- facebook automatic mode

  @Test fun parsesFacebookAnswers() {
    val ok = FbApi.parse(200, """{"id":"99","secure_stream_url":"rtmps://live-api-s.facebook.com:443/rtmp/FB-99-0-Ab"}""")
    assertEquals("99", ok.getString("id"))
    try {
      FbApi.parse(400, """{"error":{"message":"Error validating access token","code":190}}""")
      fail("should throw")
    } catch (e: FbApi.FbException) {
      assertTrue(e.isTokenProblem)
      assertEquals("Error validating access token", e.message)
    }
    try {
      FbApi.parse(500, "<html>oops</html>")
      fail("should throw")
    } catch (e: FbApi.FbException) {
      assertFalse(e.isTokenProblem)
    }
  }

  @Test fun createsAndEndsFacebookLive() {
    val seen = ArrayList<Pair<String, Map<String, String>>>()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { ex ->
      val body = ex.requestBody.bufferedReader().readText()
      val params = body.split("&").filter { it.contains("=") }.associate {
        URLDecoder.decode(it.substringBefore("="), "UTF-8") to URLDecoder.decode(it.substringAfter("="), "UTF-8")
      }
      seen.add(ex.requestURI.path to params)
      val (code, answer) = when {
        params["access_token"] != "good" -> 400 to """{"error":{"message":"bad token","code":190}}"""
        ex.requestURI.path == "/12345/live_videos" ->
          200 to """{"id":"777","stream_url":"rtmp://x/rtmp/K","secure_stream_url":"rtmps://live-api-s.facebook.com:443/rtmp/FB-777-0-Ab?s_bl=1&a=z"}"""
        ex.requestURI.path == "/777" -> 200 to """{"success":true}"""
        else -> 404 to """{"error":{"message":"unknown","code":100}}"""
      }
      val bytes = answer.toByteArray()
      ex.sendResponseHeaders(code, bytes.size.toLong())
      ex.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      val api = FbApi("http://127.0.0.1:${server.address.port}")
      val created = api.createLive("12345", "good", "Naye suit & saree 50% off")
      assertEquals("777", created.id)
      assertEquals("rtmps://live-api-s.facebook.com:443/rtmp/FB-777-0-Ab?s_bl=1&a=z", created.streamUrl)
      assertEquals("LIVE_NOW", seen[0].second["status"])
      assertEquals("Naye suit & saree 50% off", seen[0].second["title"])

      api.endLive("777", "good")
      assertEquals("/777", seen[1].first)
      assertEquals("true", seen[1].second["end_live_video"])

      try {
        api.createLive("12345", "expired", "")
        fail("should throw")
      } catch (e: FbApi.FbException) {
        assertTrue(e.isTokenProblem)
      }
      assertFalse(seen[2].second.containsKey("title"))

      api.createLive("12345", "good", "Test", test = true)
      assertEquals("UNPUBLISHED", seen[3].second["status"])
    } finally {
      server.stop(0)
    }
  }

  // ---------------------------------------------------------------- youtube login mode

  @Test fun cleansYouTubeTitles() {
    assertEquals("Naye suit aur saree", YtApi.cleanTitle("  Naye suit\n aur   saree "))
    assertEquals("50% off sale", YtApi.cleanTitle("50% off <sale>"))
    assertEquals("Live", YtApi.cleanTitle("   "))
    assertEquals(100, YtApi.cleanTitle("x".repeat(300)).length)
    assertEquals("नए सूट", YtApi.cleanTitle("नए सूट"))
    assertEquals("2026-12-06T10:20:30Z", YtApi.isoNow(java.util.Date(1796552430000L)))
  }

  @Test fun readsYouTubeErrors() {
    try {
      YtApi.parse(403, """{"error":{"code":403,"message":"The user is not enabled for live streaming.","errors":[{"reason":"liveStreamingNotEnabled"}]}}""")
      fail("should throw")
    } catch (e: YtApi.YtException) {
      assertTrue(e.isLiveNotEnabled)
      assertFalse(e.isLoginProblem)
    }
    try {
      YtApi.parse(401, """{"error":{"code":401,"message":"Invalid Credentials","errors":[{"reason":"authError"}]}}""")
      fail("should throw")
    } catch (e: YtApi.YtException) {
      assertTrue(e.isLoginProblem)
    }
    try {
      YtApi.parse(500, "oops")
      fail("should throw")
    } catch (e: YtApi.YtException) {
      assertFalse(e.isLoginProblem)
      assertFalse(e.isLiveNotEnabled)
    }
    assertEquals(0, YtApi.parse(204, "").length())   // delete answers with nothing
  }

  /** A pretend YouTube that remembers what it was asked. */
  private class FakeYouTube(val existingStream: Boolean, val failBind: Boolean = false, val brokenList: Boolean = false) {
    val calls = ArrayList<String>()
    val bodies = ArrayList<String>()
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base get() = "http://127.0.0.1:${server.address.port}"
    private val stream = """{"id":"S1","snippet":{"title":"UB Live"},"cdn":{"ingestionType":"rtmp","ingestionInfo":{"streamName":"abcd-1234","ingestionAddress":"rtmp://a.rtmp.youtube.com/live2","rtmpsIngestionAddress":"rtmps://a.rtmps.youtube.com/live2"}}}"""
    /** P1 waits on YouTube with "press a button to start", P2 is already over. */
    private val planned = """{"items":[
      {"id":"P1","snippet":{"title":"Silk sarees","scheduledStartTime":"2026-12-28T09:30:00Z","liveChatId":"C9"},"status":{"lifeCycleStatus":"ready"},"contentDetails":{"enableAutoStart":false,"enableDvr":false,"monitorStream":{"enableMonitorStream":true,"broadcastStreamDelayMs":0}}},
      {"id":"P2","snippet":{"title":"Old one","scheduledStartTime":"2026-12-01T09:30:00.000Z"},"status":{"lifeCycleStatus":"complete"}}]}"""
    init {
      server.createContext("/") { ex ->
        val path = ex.requestURI.path
        val query = ex.requestURI.rawQuery ?: ""
        val body = ex.requestBody.bufferedReader().readText()
        calls.add("${ex.requestMethod} $path")
        bodies.add(body)
        val auth = ex.requestHeaders.getFirst("Authorization")
        val (code, answer) = when {
          auth != "Bearer good" -> 401 to """{"error":{"code":401,"message":"Invalid Credentials","errors":[{"reason":"authError"}]}}"""
          path == "/channels" -> 200 to """{"items":[{"snippet":{"title":"Unique Boutique"}}]}"""
          path == "/liveStreams" && ex.requestMethod == "GET" && brokenList && query.contains("mine=true") ->
            500 to """{"error":{"code":500,"message":"Internal error encountered.","errors":[{"reason":"backendError"}]}}"""
          path == "/liveStreams" && ex.requestMethod == "GET" ->
            200 to (if (existingStream) """{"items":[{"id":"OLD","snippet":{"title":"Something else"},"cdn":{}},$stream]}""" else """{"items":[]}""")
          path == "/liveStreams" -> 200 to stream
          path == "/liveBroadcasts" && ex.requestMethod == "POST" -> 200 to """{"id":"B1","snippet":{"liveChatId":"C1"}}"""
          path == "/liveBroadcasts" && ex.requestMethod == "GET" && query.contains("broadcastStatus=upcoming") && brokenList ->
            500 to """{"error":{"code":500,"message":"Internal error encountered.","errors":[{"reason":"backendError"}]}}"""
          path == "/liveBroadcasts" && ex.requestMethod == "GET" -> 200 to planned
          path == "/liveBroadcasts" && ex.requestMethod == "PUT" -> 200 to """{"id":"P1"}"""
          path == "/liveChat/messages" -> 200 to (if (query.contains("pageToken=T1")) """{"nextPageToken":"T2","pollingIntervalMillis":4000,"items":[]}"""
            else """{"nextPageToken":"T1","pollingIntervalMillis":12000,"items":[{"id":"m1","snippet":{"displayMessage":" Price kya hai? "},"authorDetails":{"displayName":"Sunita"}},{"id":"m2","snippet":{"displayMessage":""},"authorDetails":{"displayName":"X"}}]}""")
          path == "/liveBroadcasts/bind" && failBind -> 403 to """{"error":{"code":403,"message":"no","errors":[{"reason":"liveStreamingNotEnabled"}]}}"""
          path == "/liveBroadcasts/bind" -> 200 to (if ((query.contains("id=B1") || query.contains("id=P1")) && query.contains("streamId=S1")) """{"id":"B1"}""" else """{"error":{"code":400,"message":"bad bind"}}""")
          path == "/liveBroadcasts/transition" -> 200 to """{"id":"B1"}"""
          path == "/liveBroadcasts" && ex.requestMethod == "DELETE" -> 204 to ""
          else -> 404 to """{"error":{"code":404,"message":"unknown"}}"""
        }
        val bytes = answer.toByteArray()
        if (code == 204) ex.sendResponseHeaders(204, -1) else {
          ex.sendResponseHeaders(code, bytes.size.toLong())
          ex.responseBody.use { it.write(bytes) }
        }
        ex.close()
      }
      server.start()
    }
  }

  @Test fun createsYouTubeLiveOnExistingStream() {
    val yt = FakeYouTube(existingStream = true)
    try {
      val api = YtApi(yt.base)
      assertEquals("Unique Boutique", api.channelTitle("good"))
      val live = api.createLive("good", "Naye suit <aaj>", unlisted = true)
      assertEquals("B1", live.broadcastId)
      assertEquals("rtmps://a.rtmps.youtube.com/live2/abcd-1234", live.streamUrl)
      assertEquals(listOf("GET /channels", "GET /liveStreams", "POST /liveBroadcasts", "POST /liveBroadcasts/bind"), yt.calls)
      val sent = org.json.JSONObject(yt.bodies[2])
      assertEquals("Naye suit aaj", sent.getJSONObject("snippet").getString("title"))
      assertEquals("unlisted", sent.getJSONObject("status").getString("privacyStatus"))
      assertTrue(sent.getJSONObject("contentDetails").getBoolean("enableAutoStart"))
      assertTrue(sent.getJSONObject("contentDetails").getBoolean("enableAutoStop"))
      api.complete("good", "B1")
      api.discard("good", "B1")
      assertEquals("POST /liveBroadcasts/transition", yt.calls[4])
      assertEquals("DELETE /liveBroadcasts", yt.calls[5])
    } finally {
      yt.server.stop(0)
    }
  }

  @Test fun makesYouTubeStreamOnFirstUseAndIsPublicByDefault() {
    val yt = FakeYouTube(existingStream = false)
    try {
      val live = YtApi(yt.base).createLive("good", "Sale", unlisted = false)
      assertEquals("rtmps://a.rtmps.youtube.com/live2/abcd-1234", live.streamUrl)
      assertEquals(listOf("GET /liveStreams", "POST /liveStreams", "POST /liveBroadcasts", "POST /liveBroadcasts/bind"), yt.calls)
      assertTrue(org.json.JSONObject(yt.bodies[1]).getJSONObject("contentDetails").getBoolean("isReusable"))
      assertEquals("public", org.json.JSONObject(yt.bodies[2]).getJSONObject("status").getString("privacyStatus"))
    } finally {
      yt.server.stop(0)
    }
  }

  @Test fun youTubeBrokenStreamListFallsBackToNewStreamThenRemembersIt() {
    val yt = FakeYouTube(existingStream = true, brokenList = true)
    try {
      val api = YtApi(yt.base)
      val first = api.createLive("good", "Sale", unlisted = true)
      assertEquals("S1", first.streamId)
      assertEquals(listOf("GET /liveStreams", "POST /liveStreams", "POST /liveBroadcasts", "POST /liveBroadcasts/bind"), yt.calls)
      yt.calls.clear()
      val second = api.createLive("good", "Sale", unlisted = true, knownStreamId = first.streamId)
      assertEquals("rtmps://a.rtmps.youtube.com/live2/abcd-1234", second.streamUrl)
      assertEquals(listOf("GET /liveStreams", "POST /liveBroadcasts", "POST /liveBroadcasts/bind"), yt.calls)
    } finally {
      yt.server.stop(0)
    }
  }

  @Test fun youTubeFailuresAreReportedAndCleanedUp() {
    val yt = FakeYouTube(existingStream = true, failBind = true)
    try {
      try {
        YtApi(yt.base).createLive("good", "Sale", unlisted = false)
        fail("should throw")
      } catch (e: YtApi.YtException) {
        assertTrue(e.isLiveNotEnabled)
      }
      // the half-made live must not be left on the channel
      assertEquals("DELETE /liveBroadcasts", yt.calls.last())
      try {
        YtApi(yt.base).createLive("expired", "Sale", unlisted = false)
        fail("should throw")
      } catch (e: YtApi.YtException) {
        assertTrue(e.isLoginProblem)
      }
    } finally {
      yt.server.stop(0)
    }
  }

  @Test fun plansYouTubeLiveForLater() {
    val yt = FakeYouTube(existingStream = true)
    try {
      val start = YtApi.parseTime("2026-12-28T09:30:00Z")!!
      val made = YtApi(yt.base).schedule("good", "Silk <sarees>", unlisted = false, startMillis = start)
      assertEquals("B1", made.id)
      assertEquals("https://youtube.com/live/B1", made.link)
      // planning must not touch the video pipe: a planned live tied to it would start by mistake
      assertEquals(listOf("POST /liveBroadcasts"), yt.calls)
      val sent = org.json.JSONObject(yt.bodies[0])
      assertEquals("Silk sarees", sent.getJSONObject("snippet").getString("title"))
      assertEquals("2026-12-28T09:30:00Z", sent.getJSONObject("snippet").getString("scheduledStartTime"))
      assertTrue(sent.getJSONObject("contentDetails").getBoolean("enableAutoStart"))
    } finally {
      yt.server.stop(0)
    }
  }

  @Test fun findsPlannedLivesAndStartsOne() {
    val yt = FakeYouTube(existingStream = true)
    try {
      val api = YtApi(yt.base)
      val list = api.upcoming("good")
      assertEquals(listOf("P1"), list.map { it.id })          // the finished one is left out
      assertEquals("Silk sarees", list[0].title)
      yt.calls.clear()
      yt.bodies.clear()
      val live = api.startScheduled("good", "P1")
      assertEquals("P1", live.broadcastId)
      assertEquals("C9", live.chatId)
      assertFalse(live.own)
      assertEquals("rtmps://a.rtmps.youtube.com/live2/abcd-1234", live.streamUrl)
      assertEquals(listOf("GET /liveStreams", "GET /liveBroadcasts", "PUT /liveBroadcasts", "POST /liveBroadcasts/bind"), yt.calls)
      val changed = org.json.JSONObject(yt.bodies[2])
      assertEquals("P1", changed.getString("id"))
      assertTrue(changed.getJSONObject("contentDetails").getBoolean("enableAutoStart"))
      assertFalse(changed.getJSONObject("contentDetails").getBoolean("enableDvr"))   // kept as it was
      assertTrue(changed.getJSONObject("contentDetails").getJSONObject("monitorStream").getBoolean("enableMonitorStream"))
      try {
        api.startScheduled("good", "P2")
        fail("should throw")
      } catch (e: YtApi.YtException) {
        assertEquals("scheduledGone", e.reason)
        assertFalse(e.isLiveNotEnabled)
      }
    } finally {
      yt.server.stop(0)
    }
  }

  @Test fun plannedLivesSurviveBrokenList() {
    val yt = FakeYouTube(existingStream = true, brokenList = true)
    try {
      val api = YtApi(yt.base)
      assertTrue(api.upcoming("good").isEmpty())               // nothing remembered: just go on
      assertEquals(listOf("P1"), api.upcoming("good", listOf("P1", "P2")).map { it.id })
      try {
        api.upcoming("expired", listOf("P1"))
        fail("should throw")
      } catch (e: YtApi.YtException) {
        assertTrue(e.isLoginProblem)
      }
    } finally {
      yt.server.stop(0)
    }
  }

  @Test fun offersOnlyLivesPlannedForAboutNow() {
    val h = 3_600_000L
    val now = 1_000 * h
    val youtube = listOf(
      YtApi.Upcoming("old", "months ago", now - 2000 * h),
      YtApi.Upcoming("soon", "in 2 hours", now + 2 * h),
      YtApi.Upcoming("late", "started 3 hours ago", now - 3 * h),
      YtApi.Upcoming("far", "next week", now + 170 * h),
      YtApi.Upcoming("", "no id", now))
    val phone = listOf(
      Planned("in 2 hours", now + 2 * h, yt = "soon", fb = "F1"),
      Planned("facebook only", now + h, fb = "F2"),
      Planned("youtube half was deleted", now + 4 * h, yt = "deleted", fb = "F3"))
    // both platforms: YouTube's list leads, Facebook halves are attached or offered alone
    assertEquals(
      listOf(Planned("facebook only", now + h, "", "F2"), Planned("in 2 hours", now + 2 * h, "soon", "F1"),
        Planned("started 3 hours ago", now - 3 * h, "late", ""), Planned("youtube half was deleted", now + 4 * h, "", "F3")),
      Planned.choices(youtube, phone, now, wantYt = true, wantFb = true))
    // YouTube only: no Facebook ids leak in
    assertEquals(listOf("soon" to "", "late" to ""),
      Planned.choices(youtube, phone, now, wantYt = true, wantFb = false).map { it.yt to it.fb })
    // Facebook only, or YouTube did not answer: what the phone remembers
    assertEquals(listOf("F2", "F1", "F3"), Planned.choices(null, phone, now, wantYt = false, wantFb = true).map { it.fb })
    assertTrue(Planned.choices(null, phone, now, wantYt = true, wantFb = false).isEmpty())
    // saved list survives a round trip and forgets what is long over
    assertEquals(phone, Planned.fromJson(Planned.toJson(phone)))
    assertTrue(Planned.fromJson("not json").isEmpty())
    assertEquals(phone, Planned.stillUseful(listOf(Planned("old", now - 100 * h, "x")) + phone, now))
    assertNull(YtApi.parseTime(""))
    assertNull(YtApi.parseTime("yesterday"))
    assertEquals(YtApi.parseTime("2026-12-01T09:30:00Z"), YtApi.parseTime("2026-12-01T09:30:00.000Z"))
    assertEquals(YtApi.parseTime("2026-12-01T09:30:00Z"), YtApi.parseTime("2026-12-01T15:00:00+05:30"))
  }

  @Test fun plansShowsAndReadsFacebookLive() {
    val seen = ArrayList<String>()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { ex ->
      val body = ex.requestBody.bufferedReader().readText()
      val q = ex.requestURI.rawQuery ?: ""
      seen.add("${ex.requestMethod} ${ex.requestURI.path} ${URLDecoder.decode(body, "UTF-8")} auth=${ex.requestHeaders.getFirst("Authorization")}")
      val path = ex.requestURI.path
      val answer = when {
        ex.requestMethod == "POST" && path == "/PAGE/live_videos" -> """{"id":"L7","permalink_url":"/page/videos/77/"}"""
        ex.requestMethod == "GET" && path == "/L7" -> """{"id":"L7","status":"SCHEDULED_UNPUBLISHED","secure_stream_url":"rtmps://live-api-s.facebook.com:443/rtmp/FB-7?a=b"}"""
        ex.requestMethod == "GET" && path == "/L8" -> """{"id":"L8","status":"VOD","secure_stream_url":"rtmps://live-api-s.facebook.com:443/rtmp/FB-8"}"""
        ex.requestMethod == "GET" && path == "/L7/comments" && q.contains("order=reverse_chronological") && !q.contains("access_token") ->
          """{"data":[{"id":"c2","message":"Second","from":{"name":"Meena"}},{"id":"c1","message":" First "},{"id":"c0","message":""}]}"""
        ex.requestMethod == "POST" && path == "/L7" -> """{"success":true}"""
        else -> """{"error":{"message":"unknown","code":100}}"""
      }
      val bytes = answer.toByteArray()
      ex.sendResponseHeaders(200, bytes.size.toLong())
      ex.responseBody.use { it.write(bytes) }
      ex.close()
    }
    server.start()
    try {
      val api = FbApi("http://127.0.0.1:${server.address.port}")
      val made = api.schedule("PAGE", "TOKEN", "Silk sarees", 1_800_000_000_000L)
      assertEquals("L7", made.id)
      assertEquals("https://www.facebook.com/page/videos/77/", made.link)
      assertTrue(seen[0].contains("status=SCHEDULED_UNPUBLISHED"))
      assertTrue(seen[0].contains("planned_start_time=1800000000&"))
      assertTrue(seen[0].contains("title=Silk sarees"))
      assertEquals("rtmps://live-api-s.facebook.com:443/rtmp/FB-7?a=b", api.scheduledStream("L7", "TOKEN").streamUrl)
      assertTrue(seen[1].endsWith("auth=Bearer TOKEN"))
      try {
        api.scheduledStream("L8", "TOKEN")
        fail("should throw")
      } catch (e: FbApi.FbException) {
        assertTrue(e.gone)
      }
      api.goLiveNow("L7", "TOKEN")
      assertTrue(seen[3].contains("status=LIVE_NOW"))
      // oldest first, empty ones dropped, a comment without a name still shown
      assertEquals(listOf(FbApi.FbComment("c1", "", "First"), FbApi.FbComment("c2", "Meena", "Second")), api.comments("L7", "TOKEN"))
    } finally {
      server.stop(0)
    }
  }

  @Test fun readsYouTubeComments() {
    val yt = FakeYouTube(existingStream = true)
    try {
      val api = YtApi(yt.base)
      assertEquals("C1", api.createLive("good", "Sale", unlisted = false).chatId)
      val first = api.chat("good", "C1")
      assertEquals(listOf(YtApi.ChatMessage("m1", "Sunita", "Price kya hai?")), first.messages)   // empty ones dropped
      assertEquals("T1", first.next)
      assertEquals(12000L, first.waitMs)
      val second = api.chat("good", "C1", first.next)
      assertTrue(second.messages.isEmpty())
      assertEquals("T2", second.next)
    } finally {
      yt.server.stop(0)
    }
  }

  @Test fun readsYouTubeIngestAddress() {
    val both = org.json.JSONObject("""{"cdn":{"ingestionInfo":{"streamName":"k","ingestionAddress":"rtmp://x/live2","rtmpsIngestionAddress":"rtmps://y/live2"}}}""")
    assertEquals("rtmps://y/live2/k", YtApi.ingestUrl(both))
    val plain = org.json.JSONObject("""{"cdn":{"ingestionInfo":{"streamName":"k","ingestionAddress":"rtmp://x/live2"}}}""")
    assertEquals("rtmp://x/live2/k", YtApi.ingestUrl(plain))
    assertNull(YtApi.ingestUrl(org.json.JSONObject("""{"cdn":{}}""")))
    assertNull(YtApi.ingestUrl(org.json.JSONObject("""{"cdn":{"ingestionInfo":{"streamName":"","ingestionAddress":"rtmp://x/live2"}}}""")))
  }
}
