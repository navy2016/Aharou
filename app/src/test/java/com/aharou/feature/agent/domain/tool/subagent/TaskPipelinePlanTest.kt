package com.aharou.feature.agent.domain.tool.subagent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.*
import org.junit.Test

class TaskPipelinePlanTest {
    private fun plan(source: String, limit: Int = 5) = TaskPipelinePlan.prepare(Json.parseToJsonElement(source).jsonArray, limit, "/project")

    @Test fun invalidTaskIsRejectedInsteadOfSilentlyRemovedFromTheGraph() {
        for (source in listOf(
            """[{"id":"valid","prompt":"work"},42]""",
            """[{"id":42,"prompt":"work"}]""",
            """[{"id":"valid","prompt":true}]""",
            """[{"id":"valid","prompt":"work","agent":{}}]""",
            """[{"id":"valid","prompt":"work"},{"id":"empty"}]""",
            """[{"id":"valid","prompt":"work","dependsOn":"other"}]""",
            """[{"id":"valid","prompt":"work","writePaths":[42]}]""")) {
            assertEquals("INVALID_ARGS", (plan(source) as TaskPipelinePlan.Plan.Rejected).error.code)
        }
    }

    @Test fun duplicateUnknownAndCyclicDependenciesFailBeforeExecution() {
        for (source in listOf(
            """[{"id":"a","prompt":"work"},{"id":"a","prompt":"work"}]""",
            """[{"id":"a","prompt":"work","dependsOn":["missing"]}]""",
            """[{"id":"a","prompt":"work","dependsOn":["b"]},{"id":"b","prompt":"work","dependsOn":["a"]}]""")) {
            assertEquals("INVALID_ARGS", (plan(source) as TaskPipelinePlan.Plan.Rejected).error.code)
        }
    }

    @Test fun laterLayerConflictIsDetectedBeforeTheFirstLayerCanRun() {
        val result = plan("""[
            {"id":"first","prompt":"read","writePaths":[]},
            {"id":"a","prompt":"write","dependsOn":["first"],"writePaths":["src"]},
            {"id":"b","prompt":"write","dependsOn":["first"],"writePaths":["src/a.kt"]}
        ]""") as TaskPipelinePlan.Plan.Rejected
        assertEquals("WRITE_CONFLICT", result.error.code)
        assertTrue(result.error.message.contains("a"))
        assertTrue(result.error.message.contains("b"))
    }

    @Test fun laterLayerCapacityIsCheckedAndZeroDisablesThePlan() {
        val source = """[{"id":"first","prompt":"read"},{"id":"a","prompt":"work","dependsOn":["first"]},{"id":"b","prompt":"work","dependsOn":["first"]}]"""
        assertEquals("TOO_MANY_IN_LAYER", (plan(source, 1) as TaskPipelinePlan.Plan.Rejected).error.code)
        assertEquals("SUBAGENTS_DISABLED", (plan(source, 0) as TaskPipelinePlan.Plan.Rejected).error.code)
    }

    @Test fun serialDependenciesAndReadOnlyPeersKeepTheirOriginalScopes() {
        val ready = plan("""[
            {"id":"a","prompt":"write","description":" two   words ","writePaths":["src"]},
            {"id":"b","prompt":"read","writePaths":[]},
            {"id":"c","prompt":"next","dependsOn":["a","b"],"writePaths":["src/a.kt"]}
        ]""") as TaskPipelinePlan.Plan.Ready
        assertEquals(listOf(listOf("a", "b"), listOf("c")), ready.layers.map { layer -> layer.map { it.id } })
        assertEquals(emptySet<String>(), ready.tasks[1].writePaths)
        assertEquals("two words", ready.tasks[0].description)
        assertNull(TaskPipelinePlan.validateLayers(ready.layers, 5, "/project"))
        assertEquals("TOO_MANY_IN_LAYER", TaskPipelinePlan.validateLayers(ready.layers, 1, "/project")?.code)
    }
}
