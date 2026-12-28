package com.agent.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RepliesTest {
    private fun filtered(vararg pieces: String): String {
        val out = StringBuilder()
        val f = ThoughtFilter { out.append(it) }
        pieces.forEach(f::feed)
        f.endTurn()
        return out.toString()
    }

    @Test fun thoughtBlockIsHiddenEvenWhenSplit() {
        assertEquals("A B", filtered("A <|chan", "nel>thou", "ght\nsecret<chan", "nel|>B"))
        assertEquals("answer", filtered("<think>hmm</think>", "answer"))
        assertEquals("x < y and <b>", filtered("x <", " y and <b>"))
        assertEquals("tag <think> stays", filtered("tag ", "<think> stays"))
        assertEquals("Step\n\nNext", cleanModelText("Step\n<|channel>thought\nplan<channel|>\nNext"))
    }

    @Test fun thoughtsAreKeptApartFromTheAnswer() {
        var thought = ""
        val out = StringBuilder()
        val f = ThoughtFilter({ thought += it }) { out.append(it) }
        listOf("<|channel>thought pl", "an<chan", "nel|>done").forEach(f::feed)
        f.endTurn()
        assertEquals(" plan", thought)
        assertEquals("done", out.toString())

        val run = ToolRun()
        run.position = { 0 }
        run.addThought("first ")
        run.addThought("idea")
        run.endThought()
        assertFalse(run.hasEvents)
        val meta = run.json()
        val saved = JSONObject(meta).getJSONArray("tools").getJSONObject(0)
        assertEquals("first idea", saved.getString("text"))
        assertEquals("done", saved.getString("state"))
        assertEquals("", actionLog(listOf(meta)))
        assertEquals(listOf(null, "answer"), timeline("answer", listOf(saved)).map { it.text })
    }

    @Test fun onlyDestructiveCommandsStayGuarded() {
        assertTrue(isDestructive("cd /sdcard && rm -rf Download"))
        assertTrue(isDestructive("git push origin main --force"))
        assertFalse(isDestructive("ls -R ~ && rm notes.tmp"))
        assertFalse(isDestructive("git push origin unified"))
        val clipped = clipOutput("A".repeat(3000) + "B".repeat(5000))
        assertTrue(clipped.startsWith("AAAA") && clipped.endsWith("BBBB") && "cut here" in clipped)
    }

    @Test fun toolsSitWhereTheyRan() {
        fun tool(name: String, at: Int) = JSONObject().put("name", name).put("at", at)
        val parts = timeline("one two three", listOf(tool("termux_shell", 3), tool("create_file", 7), tool("read_workspace_file", 7)))
        assertEquals(listOf("one", null, " two", null, " three"), parts.map { it.text })
        assertEquals(1, parts[1].tools.size)
        assertEquals(2, parts[3].tools.size)
        // Old saved replies keep the card on top.
        val old = timeline("text", listOf(JSONObject().put("name", "create_file")))
        assertEquals(listOf(null, "text"), old.map { it.text })
    }

    @Test fun eventsRememberPositionAndCommandOutput() {
        val run = ToolRun()
        run.textOffset = { 12 }
        val tool = AgentTool("termux_shell", "shell", listOf(Param("command", "c"))) { _, _ -> "exit 2\nboom\n" }
        tool.execute("""{"command":"ls /nope"}""", run)
        val e = JSONObject(run.json()).getJSONArray("tools").getJSONObject(0)
        assertEquals(12, e.getInt("at"))
        assertEquals("shell", e.getString("kind"))
        assertEquals("ls /nope", e.getString("shellCommand"))
        assertEquals("boom", e.getString("shellOutput"))
        assertEquals(2, e.getInt("exitCode"))
        assertEquals("failed", e.getString("state"))
    }

    @Test fun mcpShellResultIsRead() {
        val r = parseShellResult("""{"exit_code":0,"timed_out":false,"output":"hello\n"}""")
        assertEquals("hello", r.output)
        assertEquals(0, r.exitCode)
        assertTrue(isCommandTool("mcp_7f92d9b5_shell_exec"))
    }

    @Test fun announcingWithoutDoingIsDetected() {
        assertTrue(promisesAction("Main pehla step shuru kar raha hoon... Thoda intezar kijiye."))
        assertTrue(promisesAction("**Action:** Checking Python and installing it if missing."))
        assertFalse(promisesAction("Kya main `sys_mod.py` banana shuru karun?"))
        assertFalse(promisesAction("2 + 3 = 5"))
    }
}
