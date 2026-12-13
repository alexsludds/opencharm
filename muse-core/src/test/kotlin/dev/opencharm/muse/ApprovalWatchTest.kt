package dev.opencharm.muse

import dev.opencharm.muse.ApprovalWatch.Change
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApprovalWatchTest {
    private fun ev(s: String) = Json.parseToJsonElement(s) as JsonObject
    private fun status(code: String, more: String = "") = ev("""{"type":"event","event":"agent.status","payload":{"activity_code":"$code"$more}}""")

    @Test fun startsOnceAndEndsWhenMuseMovesOn() {
        val w = ApprovalWatch()
        assertNull(w.onEvent("main", status("working")))
        assertEquals(Change.STARTED, w.onEvent("main", status("needs_approval")))
        assertNull("a reconnect repeats it", w.onEvent("main", status("needs_approval")))
        assertNull("the same one seen from Kip's own chat", w.onEvent("side", status("needs_approval")))
        assertNull(w.onEvent("main", status("working")))
        assertEquals(Change.ENDED, w.onEvent("side", status("online")))
    }

    @Test fun anotherThreadDoesNotEndIt() {
        val w = ApprovalWatch()
        assertEquals(Change.STARTED, w.onEvent("main", status("needs_approval")))
        assertNull(w.onEvent("main", status("online", ""","is_thread":true""")))
        assertNull(w.onEvent("main", ev("""{"type":"event","event":"task.status","payload":{"status":"running"}}""")))
        assertEquals(Change.ENDED, w.clear())
    }

    @Test fun shapeHoldsNoValues() {
        val s = ApprovalWatch.shape(ev("""{"approvals":[{"id":"a1","text":"Email Sam","ok":true,"n":3,"x":null}]}"""))
        assertEquals("{approvals:[1 x {id:text,text:text,ok:bool,n:num,x:null}]}", s)
    }
}
