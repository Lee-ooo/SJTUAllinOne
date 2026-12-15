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
