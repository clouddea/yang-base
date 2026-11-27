package com.cloudea.yangbase.ms

import com.cloudea.yangbase.common.SqlException
import com.cloudea.yangbase.common.metrics.MetricsRegistry
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * MS 客户端的重试**看得见**（issue #30 的验收项之一）。
 *
 * ## 为什么先做指标、再谈重试策略
 *
 * #30 要决定「哪些调用可以自动重放、重试上限多少、谁来重试」。这三个问题都依赖
 * 同一个前提：**先能观测到换人期间到底发生了什么**。没有 `yb_meta_retries_total{reason}`
 * 就调退避与上限，等于凭感觉改参数——而这类参数改错的症状是「偶发变慢」，
 * 只有指标能把它变成一条可以对比的曲线。
 *
 * 这里钉住三件事：
 *
 * 1. NotLeader 重试计入 `reason="not_leader"`，且**只计会再试一次的那些**；
 * 2. 联系不上计入 `reason="unreachable"`——与上面分开，因为排查方向完全不同；
 * 3. **「结果未知」的响应绝不自动重放**（`MetaResponse.Error`）：直接抛给调用方，
 *    重试计数不涨。这条是 #19 定下的语义，不能被「加重试」顺手破坏。
 */
class MetaClientRetryMetricsTest {

    /** 按脚本应答的传输层：第 n 次调用返回 `script[n]`，越界后返回 `then`。 */
    private class ScriptedTransport(
        private val script: List<suspend () -> MetaResponse>,
        private val then: suspend () -> MetaResponse,
    ) : MetaTransport {
        var calls = 0
            private set

        override suspend fun call(target: String, request: MetaRequest): MetaResponse {
            val i = calls++
            return if (i < script.size) script[i]() else then()
        }

        override suspend fun raft(target: String, message: RaftMessage): RaftMessage =
            throw UnsupportedOperationException("客户端不发 Raft 消息")
    }

    private fun counter(reg: MetricsRegistry, name: String, reason: String? = null): Long {
        val labels = if (reason == null) emptyList() else listOf("reason" to reason)
        return reg.counter(name, *labels.toTypedArray()).value()
    }

    @Test
    fun `跟随者的 NotLeader 计入 not_leader 重试`() = runBlocking<Unit> {
        val reg = MetricsRegistry()
        val transport = ScriptedTransport(
            script = listOf({ MetaResponse.NotLeader(term = 1, leaderHint = "") }),
            then = { MetaResponse.CatalogVersionValue(term = 2, version = 7) },
        )
        val client = MetaServiceClient(MetaCluster(listOf("ms-1")), transport, "cn-1", metrics = reg)

        assertEquals(7, client.catalogVersion())

        assertEquals(1, counter(reg, "yb_meta_retries_total", "not_leader"), "一次 NotLeader + 成功 = 一次重试")
        assertEquals(0, counter(reg, "yb_meta_retries_total", "unreachable"), "原因不能混着算")
        assertEquals(1, counter(reg, "yb_meta_term_changes_total"), "term 1 → 2 是一次领导权变更")
        assertEquals(2, transport.calls, "重试一次即可，不该继续打")
    }

    @Test
    fun `联系不上计入 unreachable 而不是 not_leader`() = runBlocking<Unit> {
        val reg = MetricsRegistry()
        val transport = ScriptedTransport(
            script = listOf({ throw MetaUnreachableException("ms-1") }),
            then = { MetaResponse.CatalogVersionValue(term = 1, version = 3) },
        )
        val client = MetaServiceClient(MetaCluster(listOf("ms-1")), transport, "cn-1", metrics = reg)

        assertEquals(3, client.catalogVersion())

        assertEquals(1, counter(reg, "yb_meta_retries_total", "unreachable"))
        assertEquals(0, counter(reg, "yb_meta_retries_total", "not_leader"))
    }

    @Test
    fun `结果未知的响应不自动重放`() = runBlocking<Unit> {
        val reg = MetricsRegistry()
        val transport = ScriptedTransport(
            script = listOf({ MetaResponse.Error(term = 5, message = "领导者已变更，这笔写入结果未知，请重试") }),
            then = { MetaResponse.CatalogVersionValue(term = 5, version = 9) },
        )
        val client = MetaServiceClient(MetaCluster(listOf("ms-1")), transport, "cn-1", metrics = reg)

        val e = assertFailsWith<SqlException> { client.bumpCatalogVersion() }

        assertEquals(1, transport.calls, "「结果未知」必须原样交给调用方判定，客户端不得替它重放")
        assertEquals(0, counter(reg, "yb_meta_retries_total", "not_leader"))
        assertEquals(0, counter(reg, "yb_meta_retries_total", "unreachable"))
        assertEquals(5, client.currentTerm(), "错误响应里的任期仍然要看见：它是判断锁失效的依据")
        assert(e.message!!.contains("结果未知"))
    }
}
