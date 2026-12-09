package dev.seo1.sd2drive

import dev.seo1.sd2drive.data.api.ApiException
import dev.seo1.sd2drive.data.api.ApiJson
import dev.seo1.sd2drive.data.api.CardAction
import dev.seo1.sd2drive.data.api.HttpBackend
import dev.seo1.sd2drive.data.api.Settings
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** DTO 파싱과 오류 코드 처리 (Pi docs/API.md 예시 응답을 픽스처로). */
class ApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: HttpBackend

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // MockWebServer 는 127.0.0.1 → PrivateNetworkInterceptor 통과
        api = HttpBackend(server.url("/").toString().trimEnd('/'), "tok")
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun json(code: Int, body: String) = MockResponse.Builder()
        .code(code).body(body).addHeader("Content-Type", "application/json").build()

    private fun fixture(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()

    @Test
    fun statusAndDevices() = runBlocking {
        server.enqueue(json(200, fixture("status.json")))
        val s = api.status()
        assertEquals("uploading", s.state)
        assertEquals("ABCD-1234", s.current?.device_id)
        val p = s.progress!!
        assertEquals(812, p.files_total)
        assertEquals(230, p.by_type["photo"]!!.done)
        assertEquals(4402341888L, p.bytes_done)
        val d = s.devices.single()
        assertEquals("SONY_A7M2", d.label)
        assertEquals(listOf("SONY ILCE-7M2", "SONY ILCE-5100"), d.cameras)
        assertEquals(2, d.backup_status!!.missing)
        assertEquals("drive_auth", s.drive_issue?.code)
        val req = server.takeRequest()
        assertEquals("Bearer tok", req.headers["Authorization"])
        assertEquals("/api/v1/status", req.url.encodedPath)
    }

    @Test
    fun planAndPrepare() = runBlocking {
        server.enqueue(json(200, fixture("plan.json")))
        val plan = api.plan("ABCD-1234", buildJsonObject { put("x", 1) })
        assertEquals(790, plan.summary.upload_files)
        assertEquals(4, plan.summary.folders.single().counts["video"])
        assertEquals(3, plan.summary.excluded["other_files"])
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("""{"overrides":{"x":1}}""", req.body!!.utf8())

        server.enqueue(json(200, fixture("prepare_format.json")))
        val prep = api.prepare(CardAction.FORMAT, "ABCD-1234", buildJsonObject { put("fs", "auto") })
        assertFalse(prep.allowed)
        assertEquals("unbacked_files", prep.blocked_reason)
        assertEquals("exfat", prep.format?.fs)
        assertEquals(2, prep.backup_status?.missing)
        assertEquals("/api/v1/devices/ABCD-1234/format/prepare", server.takeRequest().url.encodedPath)
    }

    @Test
    fun deleteOriginalsPathAndConfirm() = runBlocking {
        server.enqueue(json(202, """{"started":true,"action":"delete_originals","device_id":"ABCD-1234"}"""))
        val st = api.confirm(CardAction.DELETE_ORIGINALS, "ABCD-1234", "c_1")
        assertTrue(st.started)
        val req = server.takeRequest()
        assertEquals("/api/v1/devices/ABCD-1234/delete-originals", req.url.encodedPath)
        assertEquals("""{"confirm_token":"c_1"}""", req.body!!.utf8())
    }

    @Test
    fun errorCodes() = runBlocking {
        val cases = listOf(
            Triple(409, """{"error":{"code":"device_busy","message":"다른 작업이 진행 중입니다.","job_id":"j_1"}}""", "device_busy"),
            Triple(403, """{"error":{"code":"unsafe_target","message":"안전 가드","reasons":["mmcblk","not_usb"]}}""", "unsafe_target"),
            Triple(410, """{"error":{"code":"token_expired","message":"만료"}}""", "token_expired"),
            Triple(401, """{"error":{"code":"unauthorized","message":"토큰"}}""", "unauthorized"),
            Triple(502, "<html>bad gateway</html>", "http_502"),
        )
        for ((code, body, expect) in cases) {
            server.enqueue(json(code, body))
            try {
                api.devices()
                fail("예외가 나야 함")
            } catch (e: ApiException) {
                assertEquals(expect, e.code)
                assertEquals(code, e.http)
                when (expect) {
                    "device_busy" -> assertEquals("j_1", e.body?.job_id)
                    "unsafe_target" -> assertEquals(listOf("mmcblk", "not_usb"), e.body?.reasons)
                    "token_expired" -> assertTrue(e.isTokenProblem)
                    "unauthorized" -> assertTrue(e.isAuth)
                }
            }
        }
    }

    @Test
    fun invalidSettingsFields() = runBlocking {
        server.enqueue(json(400, """{"error":{"code":"invalid_settings","message":"설정 값이 올바르지 않습니다","fields":{"retry_max":"0~1000"}}}"""))
        try {
            api.patchSettings(buildJsonObject { put("retry_max", 5000) })
            fail()
        } catch (e: ApiException) {
            assertEquals("0~1000", e.body?.fields?.get("retry_max"))
        }
        assertEquals("PATCH", server.takeRequest().method)
    }

    @Test
    fun connectionError() = runBlocking {
        server.close()
        try {
            api.status()
            fail()
        } catch (e: ApiException) {
            assertTrue(e.isConnection)
        }
    }

    @Test
    fun realSettingsSchemaParses() {
        val s = ApiJson.decodeFromString(Settings.serializer(), fixture("settings_real.json"))
        assertTrue(s.schema.size >= 20)
        val media = s.schema.first { it.key == "media_types" }
        assertEquals("list", media.type)
        assertEquals(listOf("사진", "영상"), media.item_options.map { it.label })
        assertEquals(1, media.min_items)
        val bw = s.schema.first { it.key == "rclone_bwlimit" }
        assertTrue(bw.nullable)
        assertTrue(s.groups.any { it.id == "drive" })
        assertTrue("media_types" in s.overridable)
    }

    @Test
    fun unknownFieldsAndTypesDoNotBreak() {
        val s = ApiJson.decodeFromString(
            Settings.serializer(),
            """{"values":{"a":{"x":1}},"schema":[{"key":"a","group":"new","type":"map","label":"새","whatever":[1,2]}],"future":true}""",
        )
        assertEquals("map", s.schema.single().type)
        assertTrue(s.groups.isEmpty())
    }

    @Test
    fun sseEvents() = runBlocking {
        val body = "id: 1\nevent: state\ndata: {\"state\":\"uploading\",\"current\":{\"device_id\":\"A\",\"job_id\":\"j\"}}\n\n" +
            ": ping\n\n" +
            "id: 2\nevent: progress\ndata: {\"job_id\":\"j\",\"files_total\":10,\"files_done\":3}\n\n"
        server.enqueue(
            MockResponse.Builder().code(200).headers(Headers.headersOf("Content-Type", "text/event-stream")).body(body).build(),
        )
        val events = api.events().take(2).toList()
        assertEquals(listOf("state", "progress"), events.map { it.event })
        assertEquals("1", events[0].id)
        assertEquals("/api/v1/events", server.takeRequest().url.encodedPath)
    }

    @Test
    fun healthHasNoAuth() = runBlocking {
        server.enqueue(json(200, """{"name":"sd2drive","version":"0.1.0","hostname":"pi"}"""))
        assertEquals("pi", api.health().hostname)
        assertNull(server.takeRequest().headers["Authorization"])
    }
}
