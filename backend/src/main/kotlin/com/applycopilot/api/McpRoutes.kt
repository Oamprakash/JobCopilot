package com.applycopilot.api

import com.applycopilot.Deps
import com.applycopilot.db.EventTypes
import com.applycopilot.db.Events
import com.applycopilot.db.McpTokenInfo
import com.applycopilot.db.McpTokens
import com.applycopilot.mcp.McpServer
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class McpTokenDto(val id: String, val label: String, val createdAt: String, val lastUsedAt: String?)

/** [endpoint] is the URL to give the AI assistant. */
@Serializable
data class McpTokensResponse(val tokens: List<McpTokenDto>, val endpoint: String, val max: Int = McpTokens.MAX_PER_USER)

@Serializable
data class CreateMcpTokenRequest(val label: String = "")

/** [token] is shown once and never stored. */
@Serializable
data class CreatedMcpTokenResponse(val token: String, val info: McpTokenDto, val endpoint: String)

private fun McpTokenInfo.toDto() = McpTokenDto(id.toString(), label, createdAt.toString(), lastUsedAt?.toString())

/** Where assistants connect: through the web app's /api proxy, like the browser does. */
private fun Deps.mcpEndpoint() = config.webBaseUrl.trimEnd('/') + "/api/mcp"

/** Creating and revoking AI-assistant tokens from the profile page. Mount inside authenticate("session"). */
fun Route.mcpTokenRoutes(deps: Deps) {
    route("/mcp-tokens") {
        get {
            val userId = call.userId()
            val tokens = deps.db.tx { c -> McpTokens.list(c, userId) }
            call.respond(McpTokensResponse(tokens.map { it.toDto() }, deps.mcpEndpoint()))
        }

        post {
            call.requireSameOrigin(deps.config)
            val userId = call.userId()
            val label = runCatching { call.receive<CreateMcpTokenRequest>() }.getOrDefault(CreateMcpTokenRequest())
                .label.trim().take(60).ifEmpty { "AI assistant" }
            val created = deps.db.tx { c ->
                McpTokens.create(c, userId, label)?.also { Events.record(c, userId, EventTypes.MCP_CONNECTED) }
            } ?: throw ApiException(HttpStatusCode.Conflict, "You can have ${McpTokens.MAX_PER_USER} assistant connections. Remove one first.")
            call.respond(CreatedMcpTokenResponse(created.second, created.first.toDto(), deps.mcpEndpoint()))
        }

        delete("/{id}") {
            call.requireSameOrigin(deps.config)
            val userId = call.userId()
            val id = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: throw ApiException(HttpStatusCode.NotFound, "Connection not found")
            if (!deps.db.tx { c -> McpTokens.revoke(c, userId, id) }) throw ApiException(HttpStatusCode.NotFound, "Connection not found")
            call.respond(OkResponse())
        }
    }
}

/**
 * The MCP endpoint (Streamable HTTP, stateless). Authenticated by an MCP token as a bearer token, not the session
 * cookie, so a browser can't be tricked into calling it and the same-origin check isn't needed. Mount outside
 * authenticate().
 */
fun Route.mcpRoutes(deps: Deps, server: McpServer) {
    route("/mcp") {
        post {
            val header = call.request.headers[HttpHeaders.Authorization].orEmpty()
            val token = header.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()?.takeIf { it.length in 20..120 }
            val userId = token?.let { t -> deps.db.tx { c -> McpTokens.userFor(c, t) } }
            if (userId == null) {
                call.response.header(HttpHeaders.WWWAuthenticate, "Bearer realm=\"${deps.config.appName}\"")
                call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Create a token under Profile → AI assistants in ${deps.config.appName} and send it as a Bearer token"))
                return@post
            }
            val body = call.receiveText()
            if (body.length > MAX_BODY) {
                call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("Request too large"))
                return@post
            }
            val reply = server.handle(body, userId)
            if (reply.body == null) {
                call.respond(HttpStatusCode.fromValue(reply.status))
            } else {
                call.respondText(reply.body, ContentType.Application.Json, HttpStatusCode.fromValue(reply.status))
            }
        }
        // Stateless server: no stream for server-to-client messages (GET) and no session to end (DELETE).
        get {
            call.response.header(HttpHeaders.Allow, "POST")
            call.respond(HttpStatusCode.MethodNotAllowed)
        }
        delete {
            call.response.header(HttpHeaders.Allow, "POST")
            call.respond(HttpStatusCode.MethodNotAllowed)
        }
    }
}

private const val MAX_BODY = 100_000
