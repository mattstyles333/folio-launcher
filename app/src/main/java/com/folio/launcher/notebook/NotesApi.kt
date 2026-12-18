package com.folio.launcher.notebook

import com.folio.launcher.FolioApp
import com.folio.launcher.hub.HubClient
import com.folio.launcher.hub.HubProtocol
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal class Note(val id: String, val time: Instant, val title: String, val text: String)
internal class NotesPage(val items: List<Note>, val before: String?)

internal class NotesApi(private val app: FolioApp, val address: String) {
    private companion object {
        val client = HubClient(readMs = 90_000).http
    }

    private suspend fun <T> request(
        path: String = "", query: String? = null, before: String? = null,
        method: String = "GET", body: RequestBody? = null, parse: (JSONObject) -> T,
    ): T? = withContext(Dispatchers.IO) {
        runCatching {
            val prefs = app.prefsStore.data.first()
            check(address == prefs.hubAddress && HubProtocol.parseAddress(address) == address && prefs.hubToken.isNotBlank())
            val url = "$address/v1/notes".toHttpUrl().newBuilder()
            if (path.isNotEmpty()) url.addPathSegment(path)
            if (query != null) url.addQueryParameter("q", query).addQueryParameter("limit", "30")
            if (before != null) url.addQueryParameter("before", before)
            val req = Request.Builder().url(url.build()).method(method, body)
                .header("Authorization", "Bearer ${prefs.hubToken}").build()
            client.newCall(req).execute().use {
                if (method == "DELETE") {
                    check(it.code == 204)
                    parse(JSONObject())
                } else {
                    check(it.code == 200 || (method == "POST" && it.code == 201))
                    parse(JSONObject(it.body.string()))
                }
            }
        }.getOrNull()
    }

    private fun note(o: JSONObject) = Note(o.getString("id"), Instant.parse(o.getString("created_at")),
        o.getString("title"), o.getString("text"))

    suspend fun list(q: String, before: String?) = request(query = q, before = before) { o ->
        val items = o.getJSONArray("items")
        NotesPage(List(items.length()) { note(items.getJSONObject(it)) },
            if (o.isNull("next_before")) null else o.getString("next_before"))
    }

    suspend fun get(id: String) = request(id, parse = ::note)
    suspend fun delete(id: String) = request(id, method = "DELETE") { true } == true
    suspend fun edit(id: String, text: String) =
        request(id, method = "PATCH", body = JSONObject().put("text", text).json(), parse = ::note)

    private fun JSONObject.json() = toString().toRequestBody("application/json".toMediaType())

    suspend fun send(file: File, time: Instant): Boolean {
        val id = file.nameWithoutExtension
        val meta = JSONObject().put("id", id).put("created_at", time.toString())
        if (file.extension == "txt") {
            return request(method = "POST", body = meta.put("text", file.readText()).json()) {
                it.getString("id") == id
            } == true
        }
        val upload = File("$file.mp4")
        try {
            packageAudio(file, upload)
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("meta", meta.toString())
                .addFormDataPart("audio", "note.m4a", upload.asRequestBody("audio/mp4".toMediaType()))
                .build()
            return request("audio", method = "POST", body = body) { it.getString("id") == id } == true
        } finally {
            upload.delete()
        }
    }
}
