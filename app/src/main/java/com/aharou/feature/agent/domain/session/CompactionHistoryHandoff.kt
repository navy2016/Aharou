package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.id

internal fun mergeCompactionHistory(
    snapshot: CompactionSourceSnapshot,
    current: List<AgentMessageEntity>,
    rebuilt: List<AgentMessage>,
    runtimeTail: List<AgentMessage>,
): List<AgentMessage> {
    val before = snapshot.rows.associateBy { it.id }
    val after = current.associateBy { it.id }
    val runtime = runtimeTail.associateBy { it.id }
    val kept = rebuilt.map { message ->
        val old = before[message.id]
        val latest = after[message.id]
        if (old != null && latest != null && summarySourceFingerprint(old) == summarySourceFingerprint(latest))
            runtime[message.id] ?: message else message
    }.toMutableList()
    val present = kept.mapTo(hashSetOf()) { it.id }
    // 未落库的当前输入/工具图像属于本轮；已经有数据库身份而被删除的消息不能从内存复活。
    runtimeTail.forEachIndexed { index, message ->
        if (message.id in before || message.id in after || !present.add(message.id)) return@forEachIndexed
        val previous = runtimeTail.take(index).lastOrNull { prior -> kept.any { it.id == prior.id } }
        val next = runtimeTail.drop(index + 1).firstOrNull { later -> kept.any { it.id == later.id } }
        val position = when {
            previous != null -> kept.indexOfFirst { it.id == previous.id } + 1
            next != null -> kept.indexOfFirst { it.id == next.id }
            else -> kept.size
        }
        kept.add(position, message)
    }
    return kept
}
