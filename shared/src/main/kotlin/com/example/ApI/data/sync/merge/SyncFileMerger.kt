package com.example.ApI.data.sync.merge

import com.example.ApI.data.model.ApiKey
import com.example.ApI.data.model.AppSettings
import com.example.ApI.data.model.CustomProviderConfig
import com.example.ApI.data.model.FullCustomProviderConfig
import com.example.ApI.data.model.GitHubConnection
import com.example.ApI.data.model.GoogleWorkspaceConnection
import com.example.ApI.data.model.UserChatHistory
import com.example.ApI.data.repository.ChatFiles
import com.example.ApI.data.repository.ChatStorageForm
import com.example.ApI.util.AppLogger
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * Merges one synced file (local vs remote against the last synced base), dispatching by
 * filename to [ChatHistoryMerger] or [JsonMerger] with a per-file policy.
 *
 * [mergeFile] never throws: unparseable local → remote (except files with device-local keys, see
 * [mergeTyped]), unparseable remote → local, unparseable base → treated as absent (2-way). Output is encoded with the given [Json] (the app's storage
 * format), so it is exactly what the app itself would write.
 */
object SyncFileMerger {
    private const val TAG = "SyncFileMerger"

    /** Typed file shapes (verified against the models and their storage managers). */
    private sealed class FileKind {
        object ChatHistory : FileKind()
        class Typed<T>(
            val serializer: KSerializer<T>,
            val policy: JsonMergePolicy,
            val fillIds: Boolean = false,
            /** JSON `null` = disconnected (auth files): see [connectionMerge]. */
            val nullIsDisconnect: Boolean = false,
            /** Fields a client older than the field drops on rewrite: see [restoreDropped]. */
            val keepIfDropped: Set<String> = emptySet()
        ) : FileKind()
        object Generic : FileKind()
    }

    /** `app_settings.json`: `remoteSync` (credentials) and `current_user` are per device. */
    val APP_SETTINGS_POLICY = JsonMergePolicy(
        deviceLocalKeys = setOf("remoteSync", "current_user"),
        unkeyedArraysAsSets = true  // enabledTools, excludedToolIds, starredModels
    )

    /** A list of objects keyed by `id` (api keys, custom providers). */
    val KEYED_LIST_POLICY = JsonMergePolicy(identityKeys = listOf("id"))

    /** A single connection object whose token/user fields must stay consistent. */
    val ATOMIC_POLICY = JsonMergePolicy(atomicPaths = setOf(""))

    private fun kindOf(filename: String): FileKind = when {
        // The chat files, the groups file and the legacy single file: all chat histories (ChatFiles)
        ChatFiles.isChatHistoryFile(filename) -> FileKind.ChatHistory
        filename == "app_settings.json" -> FileKind.Typed(AppSettings.serializer(), APP_SETTINGS_POLICY)
        filename.startsWith("api_keys_") ->
            FileKind.Typed(ListSerializer(ApiKey.serializer()), KEYED_LIST_POLICY, fillIds = true, keepIfDropped = setOf("projectId"))
        filename.startsWith("full_custom_providers_") ->
            FileKind.Typed(ListSerializer(FullCustomProviderConfig.serializer()), KEYED_LIST_POLICY, fillIds = true)
        filename.startsWith("custom_providers_") ->
            FileKind.Typed(ListSerializer(CustomProviderConfig.serializer()), KEYED_LIST_POLICY, fillIds = true)
        // JSON `null` = disconnected (ExternalConnectionsManager.DISCONNECTED: file deletions don't
        // sync, so a disconnect is an ordinary value that wins 3-way against an untouched connection)
        filename.startsWith("github_auth_") ->
            FileKind.Typed(GitHubConnection.serializer().nullable, ATOMIC_POLICY, nullIsDisconnect = true)
        filename.startsWith("google_workspace_auth_") ->
            FileKind.Typed(GoogleWorkspaceConnection.serializer().nullable, ATOMIC_POLICY, nullIsDisconnect = true)
        filename == "skills_enabled.json" ->
            FileKind.Typed(MapSerializer(String.serializer(), Boolean.serializer()), JsonMergePolicy())
        filename == "skills_sources.json" ->
            FileKind.Typed(MapSerializer(String.serializer(), String.serializer()), JsonMergePolicy())
        else -> FileKind.Generic
    }

    fun mergeFile(filename: String, base: String?, local: String, remote: String, json: Json): String {
        return try {
            mergeUnchecked(filename, base, local, remote, json)
        } catch (e: Throwable) {
            AppLogger.e("[$TAG] Unexpected failure merging $filename; keeping local", e)
            local
        }
    }

    /**
     * Like [mergeFile], but null instead of a fallback when the merge can't really be done: the
     * remote copy does not parse as the file's model, or the merge failed unexpectedly.  The sync
     * engine then leaves both copies untouched (the fallback "keep local" would otherwise be
     * uploaded over a remote copy nobody merged).
     */
    fun tryMergeFile(filename: String, base: String?, local: String, remote: String, json: Json): String? {
        if (!isValid(filename, remote, json)) return null
        return try {
            mergeUnchecked(filename, base, local, remote, json)
        } catch (e: Throwable) {
            AppLogger.e("[$TAG] Unexpected failure merging $filename", e)
            null
        }
    }

    private fun mergeUnchecked(filename: String, base: String?, local: String, remote: String, json: Json): String =
        when (val kind = kindOf(filename)) {
            FileKind.ChatHistory -> mergeChatHistory(base, local, remote, json)
            is FileKind.Typed<*> -> mergeTyped(kind, filename, base, local, remote, json)
            FileKind.Generic -> mergeGeneric(base, local, remote, json)
        }

    /**
     * True when [a] and [b] hold the same synced content, so neither side needs the other's
     * copy: equal after decoding through the file's model, ignoring device view state (a chat's
     * `currentVariantPath` and the `messages` derived from it) and device-local keys
     * (`app_settings.json`: `remoteSync`, `current_user`). Formatting differences don't count.
     * Text that doesn't parse is compared verbatim.
     */
    fun sameContent(filename: String, a: String, b: String, json: Json): Boolean {
        if (a == b) return true
        return try {
            val ca = comparable(filename, a, json)
            val cb = comparable(filename, b, json)
            ca != null && ca == cb
        } catch (e: Throwable) {
            false
        }
    }

    /** True when [text] parses as [filename]'s model (never upload a file that doesn't). */
    fun isValid(filename: String, text: String, json: Json): Boolean = try {
        comparable(filename, text, json) != null
    } catch (e: Throwable) {
        false
    }

    private fun comparable(filename: String, text: String, json: Json): Any? = when (val kind = kindOf(filename)) {
        FileKind.ChatHistory -> {
            val element = parseElement(json, text)
            element?.let { json.decodeFromJsonElement(UserChatHistory.serializer(), fillChatHistoryIds(it)) }?.let { h ->
                h.copy(chat_history = h.chat_history.map { chat ->
                    if (chat.messageNodes.isEmpty()) chat.copy(currentVariantPath = emptyList())
                    else chat.copy(messages = emptyList(), currentVariantPath = emptyList())
                })
            }
        }
        is FileKind.Typed<*> -> canonicalTyped(kind, filename, text, json)?.let { element ->
            if (element is JsonObject && kind.policy.deviceLocalKeys.isNotEmpty()) {
                JsonObject(element.filterKeys { it !in kind.policy.deviceLocalKeys })
            } else element
        }
        FileKind.Generic -> parseElement(json, text)
    }

    private fun <T> canonicalTyped(kind: FileKind.Typed<T>, filename: String, text: String, json: Json): JsonElement? {
        val withDefaults = Json(json) { encodeDefaults = true }
        val element = parseElement(json, text)
            ?.let { if (kind.fillIds) fillListIds(filename, it) else it }
            ?: return null
        // Not `?.let`: a nullable model (auth files) legitimately decodes JSON null to null
        return withDefaults.encodeToJsonElement(kind.serializer, json.decodeFromJsonElement(kind.serializer, element))
    }

    // ---------------------------------------------------------------------------------

    private fun parseElement(json: Json, text: String?): JsonElement? {
        if (text.isNullOrBlank()) return null
        return try {
            json.parseToJsonElement(text)
        } catch (e: Exception) {
            null
        }
    }

    private fun mergeChatHistory(base: String?, local: String, remote: String, json: Json): String {
        fun decode(text: String?): UserChatHistory? = try {
            parseElement(json, text)?.let {
                ChatStorageForm.expand(json.decodeFromJsonElement(UserChatHistory.serializer(), fillChatHistoryIds(it)))
            }
        } catch (e: Exception) {
            null
        }
        val l = decode(local) ?: return remote
        val r = decode(remote) ?: return local
        val b = decode(base)
        val merged = ChatHistoryMerger.merge(b, l, r)
        return json.encodeToString(UserChatHistory.serializer(), ChatStorageForm.compact(merged))
    }

    private fun <T> mergeTyped(
        kind: FileKind.Typed<T>,
        filename: String,
        base: String?,
        local: String,
        remote: String,
        json: Json
    ): String {
        // Explicit defaults (canonicalTyped): a value reset to its default is a value, not a missing key
        fun canonical(text: String?): JsonElement? = try {
            canonicalTyped(kind, filename, text ?: "", json)
        } catch (e: Exception) {
            null
        }
        // Device-local keys are never adopted from remote, and an unreadable local file has none
        // to keep: leave it untouched (returned as is) instead of taking remote's credentials,
        // `current_user` etc. The caller must not upload a result that does not parse.
        val parsedLocal = canonical(local) ?: return if (kind.policy.deviceLocalKeys.isEmpty()) remote else local
        val parsedRemote = canonical(remote) ?: return local
        val b = canonical(base)
        val l = restoreDropped(kind, parsedLocal, listOfNotNull(b, parsedRemote))
        val r = restoreDropped(kind, parsedRemote, listOfNotNull(b, parsedLocal))
        val merged = (if (kind.nullIsDisconnect) connectionMerge(b, l, r) else null)
            ?: JsonMerger.merge(b, l, r, kind.policy)
        return try {
            json.encodeToString(kind.serializer, json.decodeFromJsonElement(kind.serializer, merged))
        } catch (e: Exception) {
            AppLogger.e("[$TAG] Merged $filename does not fit its model; writing raw JSON", e)
            json.encodeToString(JsonElement.serializer(), merged)
        }
    }

    /**
     * A client older than a [FileKind.Typed.keepIfDropped] field rewrites the file without it, and
     * a 3-way merge would read that as "cleared". The field can't be cleared on purpose, so an
     * entry of [side] missing it takes the value from [sources], the first that has one. The merge
     * then differs from the remote copy, so it is uploaded and the server's copy is repaired too.
     */
    private fun restoreDropped(kind: FileKind.Typed<*>, side: JsonElement, sources: List<JsonElement>): JsonElement {
        if (kind.keepIfDropped.isEmpty() || side !is JsonArray) return side
        fun field(entry: JsonElement, name: String): JsonElement? =
            (entry as? JsonObject)?.get(name)?.takeIf { it !is JsonNull }
        return JsonArray(side.map { entry ->
            if (entry !is JsonObject) return@map entry
            val id = entry["id"]
            var restored: JsonObject = entry
            for (name in kind.keepIfDropped) {
                if (field(restored, name) != null) continue
                val value = sources.firstNotNullOfOrNull { source ->
                    (source as? JsonArray)?.firstOrNull { (it as? JsonObject)?.get("id") == id }?.let { field(it, name) }
                } ?: continue
                restored = JsonObject(LinkedHashMap(restored).apply { put(name, value) })
            }
            restored
        })
    }

    /**
     * Auth files (`null` = disconnected), where the generic atomic merge would be wrong:
     * - no base (first sync, held file, server rollback): `null` counts as absence — union, like
     *   a missing file — so a connection made on one side is never wiped by an old disconnect;
     * - both sides changed, one to `null`: the connection wins (modification beats deletion),
     *   matching the per-key merge of the settings' `githubConnections` / `googleWorkspaceConnections`
     *   entry, so the auth file and the entry the UI shows stay consistent.
     * Null: no special case (the atomic 3-way merge applies).
     */
    private fun connectionMerge(base: JsonElement?, local: JsonElement, remote: JsonElement): JsonElement? {
        val localNull = local is JsonNull
        val remoteNull = remote is JsonNull
        if (localNull == remoteNull) return null
        if (base == null || (base != local && base != remote)) return if (localNull) remote else local
        return null
    }

    private fun mergeGeneric(base: String?, local: String, remote: String, json: Json): String {
        val l = parseElement(json, local) ?: return remote
        val r = parseElement(json, remote) ?: return local
        val b = parseElement(json, base)
        return json.encodeToString(JsonElement.serializer(), JsonMerger.merge(b, l, r))
    }

    // ---------------------------------------------------------------------------------
    // Deterministic ids for objects stored without one (the models would otherwise invent a
    // random id on every decode, so the same legacy entry would look different on each side)
    // ---------------------------------------------------------------------------------

    private fun JsonObject.with(key: String, value: String): JsonObject =
        JsonObject(LinkedHashMap(this).apply { put(key, JsonPrimitive(value)) })

    private fun JsonObject.missing(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() } != true

    private fun fillListIds(filename: String, element: JsonElement): JsonElement {
        if (element !is JsonArray) return element
        return JsonArray(element.mapIndexed { i, e ->
            if (e is JsonObject && e.missing("id")) e.with("id", MergeSupport.nameUuid("$filename:$i:$e")) else e
        })
    }

    private fun fillMessageIds(messages: JsonElement?, seed: String): JsonElement? {
        if (messages !is JsonArray) return messages
        return JsonArray(messages.mapIndexed { i, m ->
            if (m is JsonObject && m.missing("id")) m.with("id", MergeSupport.nameUuid("$seed:msg:$i:$m")) else m
        })
    }

    private fun fillChatHistoryIds(element: JsonElement): JsonElement {
        if (element !is JsonObject) return element
        val chats = element["chat_history"] as? JsonArray ?: return element
        val filled = chats.map { chat ->
            if (chat !is JsonObject) return@map chat
            val chatId = (chat["chat_id"] as? JsonPrimitive)?.content ?: return@map chat
            val out = LinkedHashMap(chat)
            fillMessageIds(chat["messages"], chatId)?.let { out["messages"] = it }
            (chat["messageNodes"] as? JsonArray)?.let { nodes ->
                out["messageNodes"] = JsonArray(nodes.mapIndexed { ni, node ->
                    if (node !is JsonObject) return@mapIndexed node
                    var n = node
                    if (n.missing("nodeId")) n = n.with("nodeId", MergeSupport.nameUuid("$chatId:node#$ni"))
                    val nodeId = n.getValue("nodeId").jsonPrimitive.content
                    val variants = n["variants"] as? JsonArray ?: return@mapIndexed n
                    val nodeOut = LinkedHashMap(n)
                    nodeOut["variants"] = JsonArray(variants.mapIndexed { vi, variant ->
                        if (variant !is JsonObject) return@mapIndexed variant
                        var v = variant
                        if (v.missing("variantId")) v = v.with("variantId", MergeSupport.nameUuid("$chatId:$nodeId:variant#$vi"))
                        val variantId = v.getValue("variantId").jsonPrimitive.content
                        val vOut = LinkedHashMap(v)
                        (v["userMessage"] as? JsonObject)?.let { um ->
                            if (um.missing("id")) vOut["userMessage"] = um.with("id", MergeSupport.nameUuid("$chatId:$variantId:user:$um"))
                        }
                        fillMessageIds(v["responses"], "$chatId:$variantId")?.let { vOut["responses"] = it }
                        JsonObject(vOut)
                    })
                    JsonObject(nodeOut)
                })
            }
            JsonObject(out)
        }
        return JsonObject(LinkedHashMap(element).apply { put("chat_history", JsonArray(filled)) })
    }
}
