package dev.miubridge.core

import org.json.JSONObject

/** One parameter of a command, as an agent sees it in the tool's schema. */
data class Param(val type: String, val description: String)

/** A command the phone offers agents. */
data class CommandSpec(
    val description: String,
    val required: Map<String, Param> = emptyMap(),
    val optional: Map<String, Param> = emptyMap(),
    val timeoutMs: Long = 30_000,
    /** False for a call that only reads what the phone keeps and may wait: it runs beside the others instead of in turn. */
    val exclusive: Boolean = true,
)

sealed class CommandResult {
    /**
     * Success. [images] are JPEG bytes returned beside the payload (MCP image content); [media] are
     * recordings (MCP audio content, or an embedded resource for video).
     */
    data class Ok(val payload: JSONObject, val images: List<ByteArray> = emptyList(), val media: List<Media> = emptyList()) : CommandResult()

    /**
     * Failure with a short, safe message for the agent to read, and a stable [code] for a script to
     * branch on. The codes are listed in the guide; "failed" is the catch-all.
     */
    data class Error(val message: String, val code: String = "failed") : CommandResult()
}

/** What the MCP server calls; the phone layer implements it. */
interface CommandHandler {
    /** Command name → spec. Names are tool names: lowercase with underscores, such as `phone_tap`. */
    fun specs(): Map<String, CommandSpec>

    /** Markdown for the agent: what this phone is and how to drive it (MCP server instructions). */
    fun guideMarkdown(): String

    suspend fun invoke(name: String, params: JSONObject): CommandResult
}

/** A recording returned by a command: its bytes and their type (audio/mp4, video/mp4). */
class Media(val bytes: ByteArray, val mime: String)
