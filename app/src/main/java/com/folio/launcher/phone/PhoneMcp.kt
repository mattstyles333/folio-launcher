package com.folio.launcher.phone

import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The phone's MCP server as a pure JSON-RPC 2.0 handler: one text frame in, one reply frame out.
 * No Android, no network, no logging, no state: the tools are read from [tools] on every frame so
 * a switched-off tool is neither listed nor callable. A notification (no `id`) returns null.
 */
internal class PhoneMcp(
    private val tools: () -> List<PhoneTool>,
    private val version: String,
    private val serverName: String = "phone",
) {
    suspend fun handle(frame: String): String? {
        val message = try {
            Json.parseToJsonElement(frame)
        } catch (e: Throwable) {
            return parseError(JsonNull)
        }
        val request = message as? JsonObject ?: return parseError(JsonNull)
        val id = request["id"]
        val method = (request["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return parseError(id ?: JsonNull)
        if (id == null) return null
        return try {
            reply(method, request["params"] as? JsonObject, id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            parseError(id)
        }
    }

    fun listChanged(): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", "notifications/tools/list_changed")
    }.toString()

    private suspend fun reply(method: String, params: JsonObject?, id: JsonElement): String = when (method) {
        "initialize" -> replyFrame(id) {
            put("protocolVersion", (params?.get("protocolVersion") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: PROTOCOL_VERSION)
            putJsonObject("capabilities") {
                putJsonObject("tools") { put("listChanged", true) }
            }
            putJsonObject("serverInfo") {
                put("name", serverName)
                put("version", version)
            }
            put("instructions", INSTRUCTIONS)
        }
        "ping" -> replyFrame(id) {}
        "tools/list" -> replyFrame(id) {
            putJsonArray("tools") {
                for (tool in tools()) {
                    add(buildJsonObject {
                        put("name", tool.name)
                        put("description", tool.description)
                        put("inputSchema", tool.inputSchema)
                    })
                }
            }
        }
        "tools/call" -> callTool(id, params)
        else -> errorFrame(id, -32601, "Method not found")
    }

    private suspend fun callTool(id: JsonElement, params: JsonObject?): String {
        val name = (params?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val args = params?.get("arguments") as? JsonObject ?: buildJsonObject {}
        val tool = tools().firstOrNull { it.name == name }
        val result = if (tool == null) {
            PhoneToolResult("That tool is switched off on the phone.", isError = true)
        } else {
            try {
                tool.call(args)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                PhoneToolResult("The phone couldn't read that.", isError = true)
            }
        }
        return replyFrame(id) {
            putJsonArray("content") {
                val image = result.image
                if (image != null) {
                    add(buildJsonObject {
                        put("type", "image")
                        put("data", Base64.getEncoder().encodeToString(image.bytes))
                        put("mimeType", image.mimeType)
                    })
                    if (result.text.isNotBlank()) {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", result.text)
                        })
                    }
                } else {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", result.text)
                    })
                }
            }
            put("isError", result.isError)
        }
    }

    private fun replyFrame(id: JsonElement, result: JsonObjectBuilder.() -> Unit): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("result") { result() }
        }.toString()

    private fun errorFrame(id: JsonElement, code: Int, message: String): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }.toString()

    private fun parseError(id: JsonElement): String = errorFrame(id, -32700, "Parse error")

    private companion object {
        const val PROTOCOL_VERSION = "2025-11-25"
        const val INSTRUCTIONS =
            "Tools that read the owner's phone. They exist only while his home screen is showing and vanish otherwise. Call one only when the task needs it; each call is shown to him."
    }
}
