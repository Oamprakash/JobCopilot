package com.applycopilot.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpServerTest {
    private val user = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val seen = mutableListOf<Pair<UUID, Map<String, Any?>>>()

    private val echo = McpTool(
        name = "echo",
        title = "Echo",
        description = "Echoes its arguments",
        inputSchema = schema {
            string("word", "A word", required = true)
            integer("times", "How often", 1, 5)
            boolean("loud", "Shout")
            string("job_id", "A job")
        },
        readOnly = true,
    ) { userId, args ->
        seen += userId to mapOf("word" to args.string("word"), "times" to args.int("times", 1, 5), "loud" to args.bool("loud"))
        when (args.string("word")) {
            "boom" -> error("database down")
            "job" -> ToolResult("job ${args.jobId()}")
            else -> ToolResult("${args.string("word")} x${args.int("times", 1, 5) ?: 1}")
        }
    }

    private val save = McpTool("save", "Save", "Saves", schema { }, readOnly = false, idempotent = true) { _, _ -> ToolResult("ok") }

    private val server = McpServer("trulyapply", "TrulyApply", "1.0", "Use the tools.", listOf(echo, save))

    private fun send(body: String): Pair<Int, JsonObject?> = runBlocking {
        val reply = server.handle(body, user)
        reply.status to reply.body?.let { Json.parseToJsonElement(it).jsonObject }
    }

    private fun call(name: String, args: String) =
        send("""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"$name","arguments":$args}}""")

    private fun JsonObject.text() = this["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    private fun JsonObject.isError() = this["result"]!!.jsonObject["isError"]?.jsonPrimitive?.content == "true"
    private fun JsonObject.errorCode() = this["error"]!!.jsonObject["code"]!!.jsonPrimitive.int

    @Test
    fun initializeAgreesOnAVersionAndDescribesTheServer() {
        val (status, body) = send("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}""")
        assertEquals(200, status)
        val result = body!!["result"]!!.jsonObject
        assertEquals("2025-06-18", result["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals("trulyapply", result["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("false", result["capabilities"]!!.jsonObject["tools"]!!.jsonObject["listChanged"]!!.jsonPrimitive.content)
        assertEquals("Use the tools.", result["instructions"]!!.jsonPrimitive.content)
        assertEquals(1, body["id"]!!.jsonPrimitive.int)

        val (_, unknown) = send("""{"jsonrpc":"2.0","id":"a","method":"initialize","params":{"protocolVersion":"1999-01-01"}}""")
        assertEquals(McpServer.PROTOCOL_VERSIONS.first(), unknown!!["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals("a", unknown["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun notificationsAreAcceptedWithoutABody() {
        val (status, body) = send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals(202, status)
        assertNull(body)
    }

    @Test
    fun badMessagesGetJsonRpcErrors() {
        assertEquals(McpServer.PARSE_ERROR, send("{nope").second!!.errorCode())
        assertEquals(400, send("{nope").first)
        assertEquals(McpServer.INVALID_REQUEST, send("""[{"jsonrpc":"2.0","id":1,"method":"ping"}]""").second!!.errorCode())
        assertEquals(McpServer.INVALID_REQUEST, send("""{"id":1,"method":"ping"}""").second!!.errorCode())
        assertEquals(McpServer.INVALID_REQUEST, send("""{"jsonrpc":"2.0","id":{"x":1},"method":"ping"}""").second!!.errorCode())
        assertEquals(McpServer.METHOD_NOT_FOUND, send("""{"jsonrpc":"2.0","id":1,"method":"resources/list"}""").second!!.errorCode())
        assertEquals(McpServer.INVALID_PARAMS, call("nope", "{}").second!!.errorCode())
        assertEquals("{}", send("""{"jsonrpc":"2.0","id":1,"method":"ping"}""").second!!["result"].toString())
    }

    @Test
    fun toolsListHasSchemasAndAnnotations() {
        val tools = send("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""").second!!["result"]!!.jsonObject["tools"] as JsonArray
        assertEquals(listOf("echo", "save"), tools.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        val echoDef = tools[0].jsonObject
        val schema = echoDef["inputSchema"]!!.jsonObject
        assertEquals("object", schema["type"]!!.jsonPrimitive.content)
        assertEquals("""["word"]""", schema["required"].toString())
        assertEquals("false", schema["additionalProperties"].toString())
        assertEquals("5", schema["properties"]!!.jsonObject["times"]!!.jsonObject["maximum"].toString())
        val readOnly = echoDef["annotations"]!!.jsonObject
        assertEquals("true", readOnly["readOnlyHint"].toString())
        assertNull(readOnly["destructiveHint"])
        val write = tools[1].jsonObject["annotations"]!!.jsonObject
        assertEquals("false", write["readOnlyHint"].toString())
        assertEquals("false", write["destructiveHint"].toString())
        assertEquals("true", write["idempotentHint"].toString())
        // A tool without arguments still declares an (empty) object schema, and no "required".
        assertEquals("""{"type":"object","properties":{},"additionalProperties":false}""", tools[1].jsonObject["inputSchema"].toString())
    }

    @Test
    fun toolCallsGetTheUserAndCleanedArguments() {
        val (status, body) = call("echo", """{"word":"  hi ","times":99,"loud":true}""")
        assertEquals(200, status)
        assertEquals("hi x5", body!!.text())
        assertTrue(!body.isError())
        assertEquals(user to mapOf("word" to "hi", "times" to 5, "loud" to true), seen.last())

        // Wrong types read as missing rather than failing.
        assertEquals("hi x1", call("echo", """{"word":"hi","times":"3","loud":"yes"}""").second!!.text())
        assertEquals(mapOf("word" to "hi", "times" to null, "loud" to null), seen.last().second)
        // No arguments at all is fine for the server; the tool decides.
        assertEquals("null x1", call("echo", "null").second!!.text())
    }

    @Test
    fun toolFailuresBecomeToolErrorsTheModelCanRead() {
        val badId = call("echo", """{"word":"job","job_id":"not-a-uuid"}""").second!!
        assertTrue(badId.isError())
        assertEquals("Give a job_id from get_matches or get_tracker.", badId.text())

        val id = UUID.randomUUID()
        assertEquals("job $id", call("echo", """{"word":"job","job_id":"$id"}""").second!!.text())

        val logged = mutableListOf<String>()
        val quiet = McpServer("t", "T", "1", "", listOf(echo), log = { m, _ -> logged += m })
        val crashed = runBlocking { quiet.handle("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"echo","arguments":{"word":"boom"}}}""", user) }
        val crashedBody = Json.parseToJsonElement(crashed.body!!).jsonObject
        assertTrue(crashedBody.isError())
        assertTrue(crashedBody.text().startsWith("Something went wrong"))
        assertEquals(listOf("MCP tool echo failed"), logged)

        // Known errors (the app maps its own exceptions) pass their message through and aren't logged as crashes.
        val mapped = McpServer("t", "T", "1", "", listOf(echo), userMessage = { "Mapped: ${it.message}" })
        val reply = runBlocking { mapped.handle("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"echo","arguments":{"word":"boom"}}}""", user) }
        assertEquals("Mapped: database down", Json.parseToJsonElement(reply.body!!).jsonObject.text())
    }
}
