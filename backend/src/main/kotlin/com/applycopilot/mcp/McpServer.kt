package com.applycopilot.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.UUID

/**
 * A Model Context Protocol server over Streamable HTTP, stateless: each POST carries one JSON-RPC message and
 * gets one JSON reply (no sessions, no server-to-client stream). Only tools; no resources or prompts.
 * Kept free of Ktor and the database so the protocol can be tested on its own; [McpRoutes] does the HTTP side
 * and [TrulyApplyTools] the tools.
 */
class McpServer(
    private val name: String,
    private val title: String,
    private val version: String,
    private val instructions: String,
    tools: List<McpTool>,
    /** A message the AI can show the user for an error a tool threw, or null for an unexpected one. */
    private val userMessage: (Throwable) -> String? = { (it as? ToolError)?.message },
    private val log: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val tools = tools.associateBy { it.name }

    init {
        require(this.tools.size == tools.size) { "Duplicate tool names" }
    }

    /** Handles one HTTP request body for the user the bearer token belongs to. */
    suspend fun handle(body: String, userId: UUID): McpReply {
        val msg = runCatching { Json.parseToJsonElement(body) }.getOrNull()
            ?: return McpReply(400, error(JsonNull, PARSE_ERROR, "Parse error"))
        // JSON-RPC batches were removed from MCP in 2025-06-18; one message per request.
        if (msg !is JsonObject || msg.str("jsonrpc") != "2.0" || msg.str("method") == null) {
            return McpReply(400, error(JsonNull, INVALID_REQUEST, "Invalid Request"))
        }
        val method = msg.str("method")!!
        val id = msg["id"] ?: return McpReply(202, null) // a notification, e.g. notifications/initialized
        if (id !is JsonPrimitive || id is JsonNull) return McpReply(400, error(JsonNull, INVALID_REQUEST, "Invalid id"))
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())

        return when (method) {
            "initialize" -> McpReply(200, result(id, initializeResult(params.str("protocolVersion"))))
            "ping" -> McpReply(200, result(id, JsonObject(emptyMap())))
            "tools/list" -> McpReply(200, result(id, buildJsonObject { put("tools", JsonArray(tools.values.map { it.definition() })) }))
            "tools/call" -> {
                val tool = params.str("name")?.let(tools::get)
                    ?: return McpReply(200, error(id, INVALID_PARAMS, "Unknown tool: ${params.str("name")}"))
                val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                McpReply(200, result(id, call(tool, userId, args).toJson()))
            }
            else -> McpReply(200, error(id, METHOD_NOT_FOUND, "Method not found: $method"))
        }
    }

    /** A failing tool is reported to the model as a tool error it can read, not as a protocol error. */
    private suspend fun call(tool: McpTool, userId: UUID, args: JsonObject): ToolResult =
        try {
            tool.handler(userId, Args(args))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            val message = userMessage(e)
            if (message == null) log("MCP tool ${tool.name} failed", e)
            ToolResult(message ?: "Something went wrong on TrulyApply's side. Try again in a minute.", isError = true)
        }

    private fun initializeResult(asked: String?) = buildJsonObject {
        put("protocolVersion", if (asked in PROTOCOL_VERSIONS) asked else PROTOCOL_VERSIONS.first())
        putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
        putJsonObject("serverInfo") {
            put("name", name)
            put("title", title)
            put("version", version)
        }
        put("instructions", instructions)
    }

    companion object {
        /** Newest first: we answer with the client's version when we know it, else our newest. */
        val PROTOCOL_VERSIONS = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
        const val PARSE_ERROR = -32700
        const val INVALID_REQUEST = -32600
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602

        private fun result(id: JsonElement, result: JsonObject) = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }.toString()

        private fun error(id: JsonElement, code: Int, message: String) = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }.toString()

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

/** [status] is the HTTP status; [body] is null for 202 Accepted. */
data class McpReply(val status: Int, val body: String?)

/** What the model reads back: plain text, flagged when it describes a failure. */
data class ToolResult(val text: String, val isError: Boolean = false) {
    fun toJson() = buildJsonObject {
        putJsonArray("content") {
            add(buildJsonObject { put("type", "text"); put("text", text) })
        }
        if (isError) put("isError", true)
    }
}

/** Thrown by a tool for a problem the user can fix; the message goes to the model as is. */
class ToolError(message: String) : Exception(message)

class McpTool(
    val name: String,
    val title: String,
    /** What the model reads to decide when to call the tool. */
    val description: String,
    val inputSchema: JsonObject,
    val readOnly: Boolean,
    val destructive: Boolean = false,
    val idempotent: Boolean = false,
    val handler: suspend (userId: UUID, args: Args) -> ToolResult,
) {
    fun definition() = buildJsonObject {
        put("name", name)
        put("title", title)
        put("description", description)
        put("inputSchema", inputSchema)
        putJsonObject("annotations") {
            put("title", title)
            put("readOnlyHint", readOnly)
            if (!readOnly) {
                put("destructiveHint", destructive)
                put("idempotentHint", idempotent)
            }
            // Everything a tool touches is the user's own TrulyApply data.
            put("openWorldHint", false)
        }
    }
}

/** Typed, forgiving access to tool arguments: a wrong type reads as missing. */
class Args(private val json: JsonObject) {
    fun string(key: String, max: Int = 200): String? =
        (json[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.take(max)?.ifEmpty { null }

    fun int(key: String, min: Int, max: Int): Int? =
        (json[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.coerceIn(min, max)

    fun bool(key: String): Boolean? = (json[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    fun uuid(key: String): UUID? = string(key, 64)?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    /** The job id every job tool needs, or a message telling the model where ids come from. */
    fun jobId(): UUID = uuid("job_id") ?: throw ToolError("Give a job_id from get_matches or get_tracker.")
}

/** A small builder for tool input schemas (JSON Schema objects). */
class SchemaBuilder {
    private val props = mutableMapOf<String, JsonObject>()
    private val required = mutableListOf<String>()

    fun string(name: String, description: String, required: Boolean = false, enum: List<String>? = null) {
        props[name] = buildJsonObject {
            put("type", "string")
            put("description", description)
            enum?.let { values -> putJsonArray("enum") { values.forEach { add(it) } } }
        }
        if (required) this.required += name
    }

    fun integer(name: String, description: String, min: Int, max: Int, required: Boolean = false) {
        props[name] = buildJsonObject {
            put("type", "integer")
            put("description", description)
            put("minimum", min)
            put("maximum", max)
        }
        if (required) this.required += name
    }

    fun boolean(name: String, description: String) {
        props[name] = buildJsonObject {
            put("type", "boolean")
            put("description", description)
        }
    }

    fun build(): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(props))
        if (required.isNotEmpty()) put("required", buildJsonArray { required.forEach { add(it) } })
        put("additionalProperties", false)
    }
}

fun schema(block: SchemaBuilder.() -> Unit): JsonObject = SchemaBuilder().apply(block).build()
