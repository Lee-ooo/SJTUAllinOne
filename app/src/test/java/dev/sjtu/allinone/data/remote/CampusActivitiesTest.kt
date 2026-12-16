package dev.sjtu.allinone.data.remote

import java.time.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class CampusActivitiesTest {
    private fun obj(json: String) = Json.parseToJsonElement(json).requireObject()
    private val row = obj("""{"id":123,"name":"志愿服务","method":1,
        "registration_time":["2026-12-15 09:00:00","2026-12-16T02:00:00Z"]}""")
    private val now = LocalDateTime.parse("2026-12-15T09:00")

    private fun api(reply: (String) -> String) = CampusApi(OkHttpClient.Builder().addInterceptor {
        val request = it.request()
        check(request.url.host == "activity.sjtu.edu.cn" && request.header("Authorization") == "Bearer fixture")
        if (request.url.encodedPath.endsWith("/home")) check(request.url.queryParameter("query") == "劳动 & 公益")
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .header("Content-Type", "application/json")
            .body(reply(request.url.encodedPath).toResponseBody()).build()
    }.build())

    @Test fun queryCombinesDetailsAndMarksPartialFailures() = runBlocking {
        val result = api { path ->
            when (path) {
                "/api/v1/activity/list/home" -> """{"code":200,"total":14,"data":[$row,{"id":124,"name":"活动"}]}"""
                "/api/v1/activity/123" -> """{"code":200,"data":{"base_info":{"introduction":"可获2个劳动学时"}}}"""
                else -> """{"code":500}"""
            }
        }.page("fixture", 1, "劳动 & 公益")
        assertTrue(result.more)
        assertEquals("2 学时", result.items.single { it.id == "123" }.labor)
        assertTrue(result.items.single { it.id == "124" }.detailFailed)
    }

    @Test fun quotaUsesLatestDetailAndRecognizesFull() {
        val list = obj("""{"id":1,"name":"活动","method":3,"signed_up_num":"7","person_num":10}""")
        assertEquals("已报名 7 / 10 人 · 剩余 3 人", parseActivity(list).quota)
        val detail = obj("""{"signed_up_num":12,"sign_up_info":{"person_num":"12"}}""")
        assertEquals("已报名 12 / 12 人 · 已报满", parseActivity(list, detail).quota)
        assertTrue(parseActivity(list, obj("""{"signed_up_num":11}""")).full)
    }

    @Test fun externalAndUnknownCountsAreNotZeroOrFull() {
        val list = obj("""{"id":1,"name":"活动","method":3,"signed_up_num":5,"person_num":5}""")
        val external = parseActivity(list, obj("""{"sign_up_info":{"sign_up_url":"https://example.org"}}"""))
        assertNull(external.enrolled)
        assertFalse(external.full)
        assertEquals(5, external.capacity)
        assertFalse(parseActivity(list, obj("""{"sign_up_info":{"method":1}}""")).full)
        assertNull(parseActivity(list, obj("""{"sign_up_info":{"person_num":0}}""")).capacity)
        assertNull(parseActivity(row).enrolled)
    }

    @Test fun availableFilterRequiresKnownVacanciesAndExcludesClosedRegistration() {
        val filter = ActivityFilter(laborOnly = false, availableOnly = true)
        val item = parseActivity(row).copy(enrolled = 0, capacity = 5)
        assertTrue(filter.matches(item, now))
        assertTrue(filter.matches(item.copy(firstCome = true, enrolled = 4), now.minusHours(1)))
        assertFalse(filter.matches(item.copy(enrolled = 5), now))
        assertFalse(filter.matches(item.copy(firstCome = true, enrolled = 6), now))
        assertFalse(filter.matches(item.copy(capacity = null), now))
        assertFalse(filter.matches(item.copy(enrolled = null), now))
        assertFalse(filter.matches(item.copy(end = now), now))
        assertFalse(filter.copy(laborOnly = true).matches(item, now))
        assertTrue(filter.copy(laborOnly = true).matches(item.copy(labor = "1 学时"), now))
    }

    @Test fun sixMatchesPrefetchBeforeScrollingAndStopOnSparseResults() {
        assertTrue(shouldPrefetch(6, 0, 0))
        assertTrue(shouldPrefetch(12, 3, 0))
        assertFalse(shouldPrefetch(12, 2, 0))
        assertTrue(shouldPrefetch(0, -1, 2))
        assertFalse(shouldPrefetch(0, -1, 3))
    }

    @Test fun batchesAppearBeforePageCompletes() = runBlocking {
        val data = (1..9).joinToString(",") { """{"id":$it,"name":"劳动学时2"}""" }
        val batches = mutableListOf<Int>()
        val result = api { """{"code":200,"total":9,"data":[$data]}""" }
            .page("fixture", 1, "劳动 & 公益") { batches.add(it.size) }
        assertEquals(listOf(4, 4, 1), batches)
        assertFalse(result.more)
    }

    @Test(expected = AuthRequiredException::class)
    fun expiredSessionDoesNotLookEmpty(): Unit = runBlocking {
        api { """{"code":401}""" }.page("fixture", 1, "劳动 & 公益")
    }

    @Test fun registrationUsesShanghaiTimeAndExclusiveDeadline() {
        val item = parseActivity(row)
        assertEquals("未开始", item.status(now.minusSeconds(1)))
        assertEquals("报名时段内", item.status(now))
        assertEquals("报名已结束", item.status(now.plusHours(25)))
        assertEquals(CAMPUS_SITE + "activity/detail/IjEyMyIg", item.link)
    }

    @Test fun customPropertyAndTimeAreReadFromDetail() {
        val detail = obj("""{"base_info":{"custom_properties":"{\"劳动教育学时\":\"1.5\"}",
            "activity_time":["2026-12-18 12:00","2026-12-18 14:00"]},"sign_up_info":{"method":2}}""")
        val item = parseActivity(row, detail)
        assertEquals("1.5 学时", item.labor)
        assertEquals("2026-12-18 12:00 至 2026-12-18 14:00", item.schedule)
        assertNull(item.start)
        assertNull(item.end)
    }

    @Test fun ignoresOrdinaryHoursAndExplicitExclusions() {
        assertNull(laborLabel(obj("""{"name":"劳动教育讲座","introduction":"志愿服务 2 小时"}""")))
        assertNull(laborLabel(obj("""{"name":"不提供劳动学时2小时"}""")))
        assertNull(laborLabel(obj("""{"custom_properties":{"劳动学时":0}}""")))
        assertEquals("2 学时", laborLabel(obj("""{"content_design":"劳动学时：<b>2</b> 学时"}""")))
    }

    @Test fun openAndUpcomingFirst() {
        val open = parseActivity(row)
        val soon = open.copy(start = now.plusHours(1))
        val ended = open.copy(end = now)
        val urgent = open.copy(end = now.plusMinutes(5))
        val unknown = open.copy(start = null, end = null)
        assertEquals(listOf(urgent, open, soon, unknown, ended),
            listOf(soon, ended, open, unknown, urgent).ordered(now))
    }

    @Test(expected = SourceChangedException::class)
    fun rejectsInvalidDetailId() {
        parseActivity(obj("""{"name":"test","id":"../other"}"""))
    }
}
