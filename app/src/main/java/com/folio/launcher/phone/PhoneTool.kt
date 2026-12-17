package com.folio.launcher.phone

import kotlinx.serialization.json.JsonObject

/**
 * One tool the phone offers to an agent over MCP. [name] is the MCP tool name (lowercase
 * snake_case), [description] the agent's one or two sentences on what comes back, [inputSchema]
 * the JSON Schema of its arguments, and [needs] the Android permissions it requires (empty when
 * none). [call] returns the text an agent reads, never anything logged.
 */
internal interface PhoneTool {
    val name: String
    val title: String
    val description: String
    val inputSchema: JsonObject
    val needs: List<String>
    suspend fun call(args: JsonObject): PhoneToolResult
}

internal data class PhoneToolResult(
    val text: String,
    val isError: Boolean = false,
    val image: PhoneImage? = null,
)

/** Image content returned by a tool; [bytes] are the encoded image, held only for the reply. */
internal class PhoneImage(val bytes: ByteArray, val mimeType: String)
