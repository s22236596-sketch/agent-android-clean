package com.agent.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread

class CloudTest {
    private val account = "0123456789abcdef0123456789abcdef"

    /** Serves one canned HTTP response per connection and records each request body. */
    private class Fake(private val responses: List<Pair<Int, String>>) : AutoCloseable {
        private val server = ServerSocket(0)
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val url = "http://127.0.0.1:${server.localPort}"
        private val worker = thread {
            runCatching {
                responses.forEach { (code, body) ->
                    server.accept().use { socket ->
                        val input = socket.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) {
                            val b = input.read()
                            if (b < 0) break
                            head.append(b.toChar())
                        }
                        val length = Regex("(?i)content-length: *(\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                        val data = ByteArray(length)
                        var read = 0
                        while (read < length) {
                            val n = input.read(data, read, length - read)
                            if (n < 0) break
                            read += n
                        }
                        requests.add(String(data, Charsets.UTF_8))
                        val bytes = body.toByteArray()
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 $code X\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes)
                            flush()
                        }
                    }
                }
            }
        }

        override fun close() {
            server.close()
            worker.join(2000)
        }
    }

    private fun sse(vararg chunks: String) = chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private fun cloud(url: String) = CloudAi({ account }, { "test-token" }, url)

    private fun request(tools: List<AgentTool> = emptyList()) =
        CloudRequest(listOf("user" to "hi", "model" to "hello"), "add 2 and 3", emptyList(), "system", tools, false, 256)

    @Test fun cloudStreamsTextAndRunsTools() {
        val toolTurn = sse(
            """{"choices":[{"delta":{"content":null,"reasoning_content":"hmm"}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"add","arguments":"{\"a\":\"2\","}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"b\":\"3\"}"}}]},"finish_reason":"tool_calls"}]}""",
        )
        val answer = sse(
            """{"choices":[{"delta":{"content":"Sum is "}}]}""",
            """{"choices":[{"delta":{"content":"5"},"finish_reason":"stop"}]}""",
            """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":4}}""",
        )
        Fake(listOf(200 to toolTurn, 200 to answer)).use { server ->
            val add = AgentTool("add", "Adds", listOf(Param("a", "a"), Param("b", "b"))) { a, _ ->
                (a.getString("a").toInt() + a.getString("b").toInt()).toString()
            }
            val run = ToolRun()
            val out = StringBuilder()
            var thoughts = 0
            cloud(server.url).generate(request(listOf(add)), run, { false }, { thoughts++ }) { out.append(it) }

            assertEquals("Sum is 5", out.toString())
            assertEquals(1, thoughts)
            assertEquals(4, run.tokens!!.getInt("output"))
            val first = JSONObject(server.requests[0])
            assertEquals(FREE_MODEL, first.getString("model"))
            assertEquals("assistant", first.getJSONArray("messages").getJSONObject(2).getString("role"))
            assertEquals("add", first.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getString("name"))
            val messages = JSONObject(server.requests[1]).getJSONArray("messages")
            val result = messages.getJSONObject(messages.length() - 1)
            assertEquals("tool", result.getString("role"))
            assertEquals("c1", result.getString("tool_call_id"))
            assertEquals("5", result.getString("content"))
        }
    }

    @Test fun cloudErrorsAreClear() {
        Fake(listOf(403 to """{"success":false,"errors":[{"code":10000,"message":"Authentication error"}]}""")).use { server ->
            val error = assertThrows(IOException::class.java) { cloud(server.url).test() }
            assertTrue(error.message!!.contains("HTTP 403"))
            assertTrue(error.message!!.contains("Authentication error"))
        }
    }

    @Test fun cloudCutStreamIsAnError() {
        Fake(listOf(200 to "data: {\"choices\":[{\"delta\":{\"content\":\"half\"}}]}\n\n")).use { server ->
            assertThrows(IOException::class.java) {
                cloud(server.url).generate(request(), ToolRun(), { false }, {}) {}
            }
        }
    }

    @Test fun cloudNeedsValidAccountId() {
        assertTrue(isCloudAccountId(account))
        assertFalse(isCloudAccountId("abc/../x"))
        assertThrows(IllegalStateException::class.java) { CloudAi({ "bad" }, { "t" }).test() }
    }

    @Test fun usedUpQuotaIsNotRetried() {
        val body = """{"errors":[{"message":"AiError: you have used up your daily free allocation of 10,000 neurons"}]}"""
        Fake(listOf(429 to body, 429 to body)).use { server ->
            val ai = CloudAi({ account }, { "test-token" }, server.url, retryDelayMs = 1)
            val error = assertThrows(CloudHttpException::class.java) { ai.generate(request(), ToolRun(), { false }, {}) {} }
            assertTrue(error.quotaOver)
            assertEquals(1, server.requests.size)
        }
    }

    @Test fun busyModelFallsBackToAnother() {
        val busy = 429 to """{"errors":[{"message":"Capacity temporarily exceeded, please try again."}]}"""
        val ok = 200 to sse("""{"choices":[{"delta":{"content":"hi"},"finish_reason":"stop"}]}""")
        Fake(listOf(busy, busy, busy, ok)).use { server ->
            val ai = CloudAi({ account }, { "test-token" }, server.url, retryDelayMs = 1)
            val out = StringBuilder()
            val label = ai.generate(request(), ToolRun(), { false }, {}) { out.append(it) }
            assertEquals("hi", out.toString())
            assertEquals("GLM 4.7 Flash", label)
            assertEquals("@cf/zai-org/glm-4.7-flash", JSONObject(server.requests[3]).getString("model"))
        }
    }

    @Test fun chosenModelGetsItsOwnThinkingParameter() {
        val ok = 200 to sse("""{"choices":[{"delta":{"reasoning_content":"plan","content":"ok"},"finish_reason":"stop"}]}""")
        Fake(listOf(ok)).use { server ->
            val ai = CloudAi({ account }, { "test-token" }, server.url, model = { freeModel("@cf/openai/gpt-oss-120b") })
            var thought = ""
            ai.generate(request(), ToolRun(), { false }, { thought += it }) {}
            val sent = JSONObject(server.requests[0])
            assertEquals("plan", thought)
            assertEquals("@cf/openai/gpt-oss-120b", sent.getString("model"))
            assertEquals("low", sent.getString("reasoning_effort"))
        }
    }
}
