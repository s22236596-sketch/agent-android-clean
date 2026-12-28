package com.agent.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalsTest {
    @Test fun allowedRequestIsNotAskedAgain() {
        val saved = mutableSetOf<String>()
        val approvals = Approvals({ saved }, { saved.add(it) }, { saved.clear() })
        var asked = 0
        approvals.onRequest = { asked++; approvals.resolve(true) }
        repeat(3) { assertTrue(approvals.ask("t", "ls", rememberAs = "cmd ls")) }
        assertEquals(1, asked)
        approvals.ask("t", "rm -rf x")
        approvals.ask("t", "rm -rf x")
        assertEquals(3, asked)
        approvals.forgetAll()
        approvals.ask("t", "ls", rememberAs = "cmd ls")
        assertEquals(4, asked)
    }

    @Test fun argumentOrderDoesNotMatter() {
        assertEquals(canonicalJson(JSONObject("""{"a":1,"b":"x"}""")), canonicalJson(JSONObject("""{"b":"x","a":1}""")))
    }
}
