package com.applycopilot.db

import com.applycopilot.core.Tokens
import java.sql.Connection
import java.time.Instant
import java.util.UUID

data class McpTokenInfo(val id: UUID, val label: String, val createdAt: Instant, val lastUsedAt: Instant?)

/** Tokens AI assistants send as `Authorization: Bearer ta_…` to the MCP server. Only hashes are stored. */
object McpTokens {
    const val PREFIX = "ta_"
    const val MAX_PER_USER = 5

    /** A new token for this user (returned once), or null when they already have [MAX_PER_USER]. */
    fun create(c: Connection, userId: UUID, label: String): Pair<McpTokenInfo, String>? {
        if (list(c, userId).size >= MAX_PER_USER) return null
        val token = PREFIX + Tokens.newToken()
        val info = c.prepareStatement(
            "INSERT INTO mcp_tokens (token_hash, user_id, label) VALUES (?, ?, ?) RETURNING id, label, created_at, last_used_at",
        ).use { st ->
            st.setString(1, Tokens.sha256Hex(token))
            st.setObject(2, userId)
            st.setString(3, label)
            st.executeQuery().use { rs ->
                rs.next()
                McpTokenInfo(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getTimestamp(4)?.toInstant())
            }
        }
        return info to token
    }

    /** The user a token belongs to, noting when it was used. Null for an unknown or revoked token. */
    fun userFor(c: Connection, token: String): UUID? {
        if (!token.startsWith(PREFIX)) return null
        return c.prepareStatement("UPDATE mcp_tokens SET last_used_at = now() WHERE token_hash = ? RETURNING user_id").use { st ->
            st.setString(1, Tokens.sha256Hex(token))
            st.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
        }
    }

    fun list(c: Connection, userId: UUID): List<McpTokenInfo> =
        c.prepareStatement("SELECT id, label, created_at, last_used_at FROM mcp_tokens WHERE user_id = ? ORDER BY created_at").use { st ->
            st.setObject(1, userId)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(McpTokenInfo(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getTimestamp(4)?.toInstant()))
                    }
                }
            }
        }

    fun revoke(c: Connection, userId: UUID, id: UUID): Boolean =
        c.prepareStatement("DELETE FROM mcp_tokens WHERE id = ? AND user_id = ?").use { st ->
            st.setObject(1, id)
            st.setObject(2, userId)
            st.executeUpdate() > 0
        }
}
