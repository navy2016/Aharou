package com.aharou.feature.agent.domain.session

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 回复落库时携带其输入历史的身份，数据库写锁内再次复核，避免检查后挂起的窗口。 */
internal class HistoryMutationContext(val sessionId: String, val version: Long) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HistoryMutationContext>
}
