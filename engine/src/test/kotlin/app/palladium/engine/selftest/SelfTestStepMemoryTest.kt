package app.palladium.engine.selftest

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SelfTestStepMemoryTest {
    @Test fun collectsMemoryDiagnosticsBeforeTheNextLoadAndIncludesTheFinalStep() {
        val host = FakeHost()
        val runner = SelfTestRunner(plan(step("First", 1.0), step("Final", 1.0)), object : SelfTestHost by host {
            override fun stepMemoryDiagnostics(stepIndex: Int): String {
                host.calls.add("memory $stepIndex")
                return "observation $stepIndex"
            }
        })
        runner.start()
        runner.onLoadFinished()
        host.now += 1000
        runner.tick()
        runner.onLoadFinished()
        host.now += 1000
        runner.tick()

        assertEquals(listOf("load https://example.com/first@1000", "memory 1", "load https://example.com/final@2000", "memory 2"), host.calls)
        val report = host.reports.last()
        assertTrue(report.contains("STATUS: finished"))
        assertEquals(listOf("memory diagnostics: observation 1", "memory diagnostics: observation 2"),
            report.lineSequence().filter { it.startsWith("memory diagnostics:") }.toList())
    }
}
