package dev.sjtu.allinone

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.sjtu.allinone.data.remote.CampusApi
import dev.sjtu.allinone.ui.CampusScreen
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CampusUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun quotaCombinesWithLaborAndAllClearsBoth() {
        val api = CampusApi(OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            val body = if (request.url.encodedPath.endsWith("/home")) {
                """{"code":200,"total":4,"data":[
                    {"id":1,"name":"劳动体验","labor_hours":1,"method":3,"signed_up_num":1,"person_num":2},
                    {"id":2,"name":"已满活动","labor_hours":1,"method":3,"signed_up_num":2,"person_num":2},
                    {"id":3,"name":"未知人数","labor_hours":1,"person_num":2},
                    {"id":4,"name":"讲座","method":1,"signed_up_num":0,"person_num":2}
                ]}"""
            } else """{"code":200,"data":{"base_info":{}}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json")
                .body(body.toResponseBody()).build()
        }.build())
        compose.setContent { CampusScreen(api) { "fixture" } }
        fun checkCount(count: Int) {
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("已查 4 项 · 显示 $count 项", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        checkCount(3)
        compose.onNodeWithText("有名额").performClick()
        checkCount(1)
        compose.onNodeWithText("劳动体验").assertIsDisplayed()
        compose.onNodeWithText("有劳动学时").performClick()
        checkCount(2)
        compose.onNodeWithText("全部").performClick()
        checkCount(4)
        compose.onNodeWithText("全部").assertIsSelected()
    }

    @Test fun quotaPausesAfterThreeFullPagesAndCanContinue() {
        val requests = CopyOnWriteArrayList<Int>()
        val api = CampusApi(OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            val page = request.url.queryParameter("page")!!.toInt()
            requests.add(page)
            // Keep the first page well beyond the prefetch threshold until the filter is applied.
            val data = (1..24).joinToString(",") { n ->
                val id = (page - 1) * 24 + n
                val count = if (page == 5 && n == 1) 0 else 1
                """{"id":$id,"name":"活动$id","labor_hours":1,"method":3,"signed_up_num":$count,"person_num":1}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json")
                .body("""{"code":200,"per_page":24,"total":120,"data":[$data]}""".toResponseBody()).build()
        }.build())
        compose.setContent { CampusScreen(api) { "fixture" } }
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("已查 24 项", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("有名额").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("继续查询", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(1, 2, 3, 4), requests.toList())
        compose.onNodeWithText("继续查询", substring = true).performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("活动97").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("活动97").assertIsDisplayed()
    }

    @Test fun prefetchAndShowQuotaWithoutTappingNextPage() {
        val requests = CopyOnWriteArrayList<Int>()
        val api = CampusApi(OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            val page = request.url.queryParameter("page")!!.toInt()
            requests.add(page)
            val data = (1..6).joinToString(",") { n ->
                val id = (page - 1) * 6 + n
                """{"id":$id,"name":"活动$id","labor_hours":1,"method":3,"signed_up_num":$n,"person_num":6}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json")
                .body("""{"code":200,"per_page":6,"total":18,"data":[$data]}""".toResponseBody()).build()
        }.build())
        compose.setContent { CampusScreen(api) { "fixture" } }
        compose.waitUntil(15_000) { requests.size >= 2 }
        compose.onNodeWithText("已报名 1 / 6 人 · 剩余 5 人").assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(5)
        compose.onNodeWithText("已报名 6 / 6 人 · 已报满").assertIsDisplayed()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("已查 18 项", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(17)
        compose.onNodeWithText("活动18").assertIsDisplayed()
        assertEquals(listOf(1, 2, 3), requests.toList())
    }
}
