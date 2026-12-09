package com.example.ApI.data.repository

import java.io.File
import java.security.MessageDigest

/**
 * Names of the files a user's chat history is stored in. Each chat has its own file, so a change
 * to one chat rewrites, uploads and merges only that chat:
 *
 * - `chat_<key>.<user>.json`: one chat, as a [com.example.ApI.data.model.UserChatHistory] holding
 *   just that chat; with no chat at all it records that the chat was deleted (a tombstone, so the
 *   deletion syncs: the sync server has no deletion of a file). `<key>` is the chat id when it is a
 *   plain id (letters, digits, dashes), else a hash of it: the chat id in the content is
 *   authoritative, never the file name.
 * - `chat_groups_<user>.json`: the groups, as a history with no chats.
 * - `chat_history_<user>.json`: the single file every chat was stored in before; split into the
 *   files above the first time it is read, then kept as `chat_history_<user>.json.pre-split`
 *   and no longer synced.
 *
 * Usernames are `[a-z0-9_]` (no dots), so the `.<user>.json` suffix names one user exactly.
 * Every file of a user's chat history is guarded by one lock ([lockAlias]): a change to the
 * history reads and writes several of them as one step.
 */
object ChatFiles {
    private const val CHAT_PREFIX = "chat_"
    private const val GROUPS_PREFIX = "chat_groups_"
    private const val LEGACY_PREFIX = "chat_history_"
    const val PRE_SPLIT_SUFFIX = ".pre-split"
    private val PLAIN_ID = Regex("[A-Za-z0-9-]{1,64}")

    fun legacyFileName(username: String) = "$LEGACY_PREFIX$username.json"
    fun groupsFileName(username: String) = "$GROUPS_PREFIX$username.json"

    fun chatFileName(username: String, chatId: String): String {
        val key = if (PLAIN_ID.matches(chatId)) chatId else "h" + sha256(chatId).take(40)
        return "$CHAT_PREFIX$key.$username.json"
    }

    /** True for the file of one chat of [username] (not the groups file, not the legacy file). */
    fun isChatFile(name: String, username: String): Boolean =
        name.startsWith(CHAT_PREFIX) && name.endsWith(".$username.json") &&
            name.removePrefix(CHAT_PREFIX).removeSuffix(".$username.json").let { PLAIN_ID.matches(it) || (it.startsWith("h") && it.length == 41) }

    /** The user whose chat file [name] is (null: not a chat file). */
    fun chatFileUser(name: String): String? {
        if (!name.startsWith(CHAT_PREFIX) || !name.endsWith(".json") || name.startsWith(GROUPS_PREFIX) || name.startsWith(LEGACY_PREFIX)) return null
        val stem = name.removeSuffix(".json")
        val dot = stem.lastIndexOf('.')
        if (dot <= CHAT_PREFIX.length) return null
        val user = stem.substring(dot + 1)
        return user.takeIf { it.isNotEmpty() && isChatFile(name, it) }
    }

    /** The user of a groups file (null: not one). */
    fun groupsFileUser(name: String): String? =
        if (name.startsWith(GROUPS_PREFIX) && name.endsWith(".json")) name.removePrefix(GROUPS_PREFIX).removeSuffix(".json").takeIf { it.isNotEmpty() } else null

    /** True for any file that holds part of a chat history (also the legacy single file). */
    fun isChatHistoryFile(name: String): Boolean =
        name.startsWith(CHAT_PREFIX) && name.endsWith(".json")

    /** The chat files of [username] in [dir]. */
    fun listChatFiles(dir: File, username: String): List<File> =
        dir.listFiles { f -> f.isFile && isChatFile(f.name, username) }?.sortedBy { it.name } ?: emptyList()

    /**
     * The file whose lock guards [file]: every file of a user's chat history shares the lock of
     * that user's legacy file name (null: [file] is not part of a chat history).
     */
    fun lockAlias(file: File): File? {
        val name = file.name
        val user = chatFileUser(name) ?: groupsFileUser(name) ?: return null
        return File(file.absoluteFile.parentFile, legacyFileName(user))
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
