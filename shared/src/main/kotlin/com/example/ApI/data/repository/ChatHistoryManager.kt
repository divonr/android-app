package com.example.ApI.data.repository

import com.example.ApI.data.model.*
import com.example.ApI.util.AppLogger
import com.example.ApI.util.AtomicFiles
import com.example.ApI.util.FileLocks
import com.example.ApI.util.FileStamp
import com.example.ApI.util.SyncHolds
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock

/**
 * Manages chat history operations: loading, saving, CRUD operations,
 * and import/export functionality. The history is stored one file per chat ([ChatFiles]).
 */
class ChatHistoryManager(
    private val internalDir: File,
    private val json: Json,
    private val downloadsDir: File? = null,
    private val onFileWritten: (java.io.File) -> Unit = {}
) {
    companion object {
        private const val TAG = "ChatHistoryManager"
        private const val PARSE_RETRY_DELAY_MS = 50L
        /** Sorts after every ISO-8601 time: a chat with no messages is the newest. */
        private const val NO_MESSAGES = "\uFFFF"


        /** Locks of the chat history files whose transform is running on this thread. */
        private val activeTransforms = object : ThreadLocal<MutableSet<ReentrantLock>>() {
            override fun initialValue(): MutableSet<ReentrantLock> = mutableSetOf()
        }
    }

    /**
     * The single file every chat of [username] was stored in before the split ([ChatFiles]). It
     * also names the history as a whole: the lock that guards every file of the history is this
     * file's ([FileLocks] via [ChatFiles.lockAlias]), and [LocalDeletions] records under it.
     */
    fun chatHistoryFile(username: String): File = File(internalDir, ChatFiles.legacyFileName(username))

    /** The file that holds chat [chatId] of [username]. */
    fun chatFile(username: String, chatId: String): File = File(internalDir, ChatFiles.chatFileName(username, chatId))

    /** The file that holds the groups of [username]. */
    fun groupsFile(username: String): File = File(internalDir, ChatFiles.groupsFileName(username))

    /** Each file's parsed content (as read: messages rebuilt), reused while the file is unchanged. */
    private class Cached(val stamp: FileStamp, val history: UserChatHistory)
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Cached>()

    /**
     * Load the chat history of [username]: the chats of its chat files (deleted ones left out)
     * and the groups of its groups file. The returned `user_name` is always [username]. Chats are
     * ordered by activity, the most recent last (a chat with no messages yet counts as the most
     * recent; equal ones by when their file was written). A chat in a group that does not exist (deleted, or not synced yet) is shown
     * without a group; its stored group is kept unless a change sets another one.
     *
     * A missing or empty file has no chats. A file that cannot be parsed is read once more (in
     * case another writer was mid-write); if it still fails its exact bytes are preserved as
     * `<file>.corrupt-<timestamp>`, sync of the file is held ([SyncHolds]) and it is left out.
     * Changes saved over it stay local until the sync engine reconciles the file with the remote
     * copy, so they never replace (or, in a 3-way merge, "delete") the account's copy.
     *
     * The legacy single file, when present, is split into the per-chat files first.
     */
    fun loadChatHistory(username: String): UserChatHistory =
        FileLocks.withLock(chatHistoryFile(username)) { readChatHistory(username).history }

    /** @param danglingGroups chat id → its stored group, cleared in [history] (no such group) */
    private class ReadResult(val history: UserChatHistory, val danglingGroups: Map<String, String>)

    private fun readChatHistory(username: String): ReadResult {
        splitLegacyFile(username)
        val groups = readFile(groupsFile(username), username)?.groups ?: emptyList()
        val groupIds = groups.mapTo(HashSet()) { it.group_id }
        val byId = LinkedHashMap<String, Chat>()
        val written = HashMap<String, Long>()
        val dangling = HashMap<String, String>()
        for (file in ChatFiles.listChatFiles(internalDir, username)) {
            val content = readFile(file, username) ?: continue
            val modified = cache[file.path]?.stamp?.modified ?: 0L
            for (chat in content.chat_history) {
                if (chat.chat_id in byId) {
                    AppLogger.w("[$TAG] Chat ${chat.chat_id} of $username found in more than one file; keeping the first")
                    continue
                }
                val group = chat.group
                written[chat.chat_id] = modified
                byId[chat.chat_id] = if (group != null && group !in groupIds) {
                    dangling[chat.chat_id] = group
                    chat.copy(group = null)
                } else chat
            }
        }
        // Same activity (e.g. no messages yet): the chat whose file was written last is the newest
        val chats = byId.values.sortedWith(compareBy<Chat> { activityOf(it) }.thenBy { written[it.chat_id] ?: 0L }.thenBy { it.chat_id })
        return ReadResult(UserChatHistory(username, chats, groups), dangling)
    }

    /** Sort key: the newest message time (ISO-8601 text); a chat with no messages sorts last. */
    private fun activityOf(chat: Chat): String {
        var newest = ""
        fun see(message: Message) {
            val time = message.datetime ?: return
            if (time > newest) newest = time
        }
        if (chat.messageNodes.isEmpty()) {
            if (chat.messages.isEmpty()) return NO_MESSAGES
            chat.messages.forEach(::see)
        } else {
            chat.messageNodes.forEach { node -> node.variants.forEach { v -> see(v.userMessage); v.responses.forEach(::see) } }
        }
        return newest
    }

    /**
     * The content of one file of the history, as read (null: missing, or unreadable — preserved
     * and held, see [loadChatHistory]).
     */
    private fun readFile(file: File, username: String): UserChatHistory? {
        val stamp = FileStamp.of(file) ?: return null
        cache[file.path]?.takeIf { it.stamp == stamp }?.let { return it.history }
        var lastError: Exception? = null
        var bytes = ByteArray(0)
        for (attempt in 0..1) {
            if (attempt > 0) Thread.sleep(PARSE_RETRY_DELAY_MS)
            try {
                // Stamp before the read: a file replaced in between is read again next time
                val before = FileStamp.of(file) ?: return null
                bytes = file.readBytes()
                val content = String(bytes, Charsets.UTF_8)
                val history = if (content.isBlank()) UserChatHistory(username, emptyList())
                    else ChatStorageForm.expand(json.decodeFromString<UserChatHistory>(content)).copy(user_name = username)
                cache[file.path] = Cached(before, history)
                return history
            } catch (e: java.io.FileNotFoundException) {
                return null
            } catch (e: Exception) {
                lastError = e
            }
        }
        cache.remove(file.path)
        AppLogger.e("[$TAG] Failed to read ${file.name} of $username; leaving it out", lastError ?: Exception("unknown"))
        preserveCorruptFile(file, bytes)
        if (!SyncHolds.isHeld(file)) SyncHolds.hold(file, "unreadable local chat file (copy kept as ${file.name}.corrupt-*)")
        return null
    }

    /**
     * Write [content] (as read: it is stored compacted, [ChatStorageForm]) to [file], the next
     * read reusing it. @return [file] when its sync is not held (the sync engine is to be told)
     */
    private fun writeFile(file: File, content: UserChatHistory): File? = try {
        AtomicFiles.write(file, json.encodeToString(ChatStorageForm.compact(content)))
        FileStamp.of(file)?.let { cache[file.path] = Cached(it, content) } ?: cache.remove(file.path)
        file.takeUnless { SyncHolds.isHeld(it) }
    } catch (e: IOException) {
        cache.remove(file.path)
        AppLogger.e("[$TAG] Failed to write ${file.name}", e)
        null
    }

    /**
     * Split the legacy single file of [username] into one file per chat and the groups file, then
     * keep it as `<name>.pre-split` (no longer read nor synced). A chat that already has a file
     * (a split that stopped half way, or a legacy file that came back) is united with it, never
     * replaced. A hold on the legacy file (an unreadable copy) passes to every file written.
     */
    private fun splitLegacyFile(username: String) {
        val legacy = chatHistoryFile(username)
        if (!legacy.isFile) return
        val bytes = try {
            legacy.readBytes()
        } catch (e: IOException) {
            AppLogger.e("[$TAG] Could not read ${legacy.name}; not splitting it now", e)
            return
        }
        val text = String(bytes, Charsets.UTF_8)
        val history = if (text.isBlank()) UserChatHistory(username, emptyList()) else try {
            ChatStorageForm.expand(json.decodeFromString<UserChatHistory>(text))
        } catch (e: Exception) {
            AppLogger.e("[$TAG] ${legacy.name} is unreadable; keeping it aside unsplit", e)
            preserveCorruptFile(legacy, bytes)
            if (!legacy.delete()) AppLogger.w("[$TAG] Could not remove unreadable ${legacy.name}")
            return
        }
        val held = SyncHolds.isHeld(legacy)
        val written = ArrayList<File>()
        fun put(file: File, incoming: UserChatHistory) {
            val existing = readFile(file, username)
            val content = if (existing == null) incoming
                else com.example.ApI.data.sync.merge.ChatHistoryMerger.merge(null, existing, incoming).copy(user_name = username)
            if (held) SyncHolds.hold(file, "split from an unreadable chat history (${legacy.name})")
            writeFile(file, content)?.let(written::add)
        }
        for (chat in history.chat_history) put(chatFile(username, chat.chat_id), UserChatHistory(username, listOf(chat)))
        if (history.groups.isNotEmpty()) put(groupsFile(username), UserChatHistory(username, emptyList(), history.groups))

        var kept = File(internalDir, legacy.name + ChatFiles.PRE_SPLIT_SUFFIX)
        if (kept.exists()) kept = File(internalDir, legacy.name + ChatFiles.PRE_SPLIT_SUFFIX + "-" + System.currentTimeMillis())
        if (!legacy.renameTo(kept)) {
            try {
                AtomicFiles.writeBytes(kept, bytes)
                if (!legacy.delete()) AppLogger.e("[$TAG] Could not remove ${legacy.name} after splitting it", IOException(legacy.path))
            } catch (e: IOException) {
                AppLogger.e("[$TAG] Could not keep ${legacy.name} aside after splitting it", e)
            }
        }
        if (held) SyncHolds.release(legacy)
        AppLogger.i("[$TAG] Split ${legacy.name} into ${history.chat_history.size} chat files (kept as ${kept.name})")
        written.forEach(onFileWritten)
    }

    /** Keep a byte-exact copy of an unreadable chat history file (once per distinct content). */
    private fun preserveCorruptFile(file: File, content: ByteArray) {
        try {
            val bytes = if (content.isNotEmpty()) content else file.readBytes()
            val prefix = "${file.name}.corrupt-"
            val alreadyKept = file.parentFile?.listFiles()?.any { other ->
                other.name.startsWith(prefix) && other.length() == bytes.size.toLong() && other.readBytes().contentEquals(bytes)
            } ?: false
            if (alreadyKept) return
            val copy = File(file.parentFile, "$prefix${System.currentTimeMillis()}")
            AtomicFiles.writeBytes(copy, bytes)
            AppLogger.w("[$TAG] Preserved unreadable ${file.name} as ${copy.name}")
        } catch (e: Exception) {
            AppLogger.e("[$TAG] Could not preserve unreadable ${file.name}", e)
        }
    }

    /**
     * Fail loudly when a chat history write runs inside a transform of the same history: the
     * outer update was computed from the history read before the inner write and would overwrite it.
     */
    private fun checkNotInTransform(file: File, username: String) {
        check(FileLocks.lockFor(file) !in activeTransforms.get()) {
            "Nested write of chat history of $username inside an updateChatHistory/modifyChatHistory " +
                "transform of the same file; return the change from the transform instead"
        }
    }

    /**
     * Replace the chat history of [username] with [chatHistory] (under the history's lock): the
     * chats that differ are written, the chats it lacks are recorded as deleted, then the sync
     * engine is told (unless sync of a file is held).
     */
    fun saveChatHistory(username: String, chatHistory: UserChatHistory) {
        if (username.isBlank()) {
            AppLogger.e("[$TAG] saveChatHistory: blank username, not saving")
            return
        }
        modifyChatHistory(username) { chatHistory.copy(user_name = username) to Unit }
    }

    /**
     * Save to the file named by `chatHistory.user_name`. Safe for histories obtained from
     * [loadChatHistory] (which always sets it to the file's username); prefer
     * [saveChatHistory] with an explicit username, or better [updateChatHistory].
     */
    fun saveChatHistory(chatHistory: UserChatHistory) = saveChatHistory(chatHistory.user_name, chatHistory)

    /**
     * Load + [transform] + save the chat history of [username] as one step under the history's
     * lock, so concurrent updates (UI, streaming, sync) never lose each other's changes.
     * [transform] must be quick and side-effect free (it runs with the lock held and must not
     * call into other files' locks, nor write this chat history itself: a nested
     * update/save of the same history throws [IllegalStateException]).
     * Only the chats that changed are written (a chat left out is recorded as deleted), and the
     * groups file only when the groups changed; returning the history unchanged writes nothing.
     * The sync hook is called after the lock is released, and not for a file whose sync is held
     * (see [loadChatHistory] for unreadable files).
     *
     * @return the history as saved (or as loaded, when nothing changed)
     */
    fun updateChatHistory(username: String, transform: (UserChatHistory) -> UserChatHistory): UserChatHistory =
        modifyChatHistory(username) { history -> transform(history).let { it to it } }

    /**
     * Delete chat [chatId] on the user's request (locked). Recorded in [LocalDeletions], so a
     * reply still streaming into it is dropped instead of restoring the chat.
     *
     * @return the history as saved
     */
    fun deleteChat(username: String, chatId: String): UserChatHistory {
        LocalDeletions.recordChat(chatHistoryFile(username), chatId)
        return updateChatHistory(username) { history ->
            history.copy(chat_history = history.chat_history.filter { it.chat_id != chatId })
        }
    }

    /**
     * Like [updateChatHistory], but [block] also returns a result for the caller.
     * Returning the loaded history unchanged writes nothing.
     */
    fun <R> modifyChatHistory(username: String, block: (UserChatHistory) -> Pair<UserChatHistory, R>): R {
        val lockFile = chatHistoryFile(username)
        checkNotInTransform(lockFile, username)
        val lock = FileLocks.lockFor(lockFile)
        var written: List<File> = emptyList()
        val result = FileLocks.withLock(lockFile) {
            val read = readChatHistory(username)
            val current = read.history
            val active = activeTransforms.get()
            active.add(lock)
            val (updated, value) = try {
                block(current)
            } finally {
                active.remove(lock)
            }
            if (updated !== current) written = writeChanges(username, read, updated)
            value
        }
        written.forEach(onFileWritten)
        return result
    }

    /** Write the files of the chats and groups that differ between [read] and [updated]. */
    private fun writeChanges(username: String, read: ReadResult, updated: UserChatHistory): List<File> {
        val before = read.history.chat_history.associateBy { it.chat_id }
        val after = LinkedHashMap<String, Chat>()
        updated.chat_history.forEach { after[it.chat_id] = it }  // a repeated id: the later copy
        val written = ArrayList<File>()
        for ((id, chat) in after) {
            val old = before[id]
            if (old === chat || old == chat) continue
            // A group hidden only because it is missing here stays stored unless changed
            val dangling = read.danglingGroups[id]
            val stored = if (dangling != null && chat.group == null && old?.group == null) chat.copy(group = dangling) else chat
            writeFile(chatFile(username, id), UserChatHistory(username, listOf(stored)))?.let(written::add)
        }
        for (id in before.keys) {
            if (id !in after) writeFile(chatFile(username, id), UserChatHistory(username, emptyList()))?.let(written::add)
        }
        if (updated.groups != read.history.groups) {
            writeFile(groupsFile(username), UserChatHistory(username, emptyList(), updated.groups))?.let(written::add)
        }
        return written
    }

    fun getChatJson(username: String, chatId: String): String? {
        return try {
            val chat = loadChatHistory(username).chat_history.find { it.chat_id == chatId }
            chat?.let { json.encodeToString(it) }
        } catch (e: Exception) {
            null
        }
    }

    fun saveChatJsonToDownloads(chatId: String, content: String): String? {
        val dir = downloadsDir ?: return null
        return try {
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val exportFile = File(dir, "${chatId}.json")
            exportFile.writeText(content)
            exportFile.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    fun addMessageToChat(username: String, chatId: String, message: Message): Chat? =
        modifyChatHistory(username) { chatHistory ->
            val targetChat = chatHistory.chat_history.find { it.chat_id == chatId }?.let {
                it.copy(messages = it.messages + message)
            } ?: return@modifyChatHistory chatHistory to null

            val otherChats = chatHistory.chat_history.filter { it.chat_id != chatId }
            // Add the updated chat at the end
            chatHistory.copy(chat_history = otherChats + targetChat) to targetChat
        }

    fun createNewChat(username: String, previewName: String, systemPrompt: String = ""): Chat {
        val chatId = UUID.randomUUID().toString()
        val newChat = Chat(
            chat_id = chatId,
            preview_name = previewName,
            messages = emptyList(),
            systemPrompt = systemPrompt
        )

        updateChatHistory(username) { it.copy(chat_history = it.chat_history + newChat) }

        return newChat
    }

    fun createNewChatInGroup(username: String, previewName: String, groupId: String, systemPrompt: String = ""): Chat {
        val chatId = UUID.randomUUID().toString()
        val newChat = Chat(
            chat_id = chatId,
            preview_name = previewName,
            messages = emptyList(),
            systemPrompt = systemPrompt,
            group = groupId
        )

        updateChatHistory(username) { it.copy(chat_history = it.chat_history + newChat) }

        return newChat
    }

    fun updateChatSystemPrompt(username: String, chatId: String, systemPrompt: String): Chat? =
        updateChatHistory(username) { chatHistory ->
            chatHistory.copy(chat_history = chatHistory.chat_history.map { chat ->
                if (chat.chat_id == chatId) chat.copy(systemPrompt = systemPrompt) else chat
            })
        }.chat_history.find { it.chat_id == chatId }

    fun replaceMessageInChat(username: String, chatId: String, oldMessage: Message, newMessage: Message): Chat? =
        modifyChatHistory(username) { chatHistory ->
            val targetChat = chatHistory.chat_history.find { it.chat_id == chatId }
                ?: return@modifyChatHistory chatHistory to null

            val updatedMessages = targetChat.messages.map { message ->
                if (message == oldMessage) newMessage else message
            }

            val updatedChat = targetChat.copy(messages = updatedMessages)
            val otherChats = chatHistory.chat_history.filter { it.chat_id != chatId }

            chatHistory.copy(chat_history = otherChats + updatedChat) to updatedChat
        }

    fun deleteMessagesFromPoint(username: String, chatId: String, fromMessage: Message): Chat? =
        modifyChatHistory(username) { chatHistory ->
            val targetChat = chatHistory.chat_history.find { it.chat_id == chatId }
                ?: return@modifyChatHistory chatHistory to null

            // Find the index of the message to delete from
            val messageIndex = targetChat.messages.indexOf(fromMessage)
            if (messageIndex == -1) return@modifyChatHistory chatHistory to targetChat // Message not found

            // Keep only messages before this index
            val updatedChat = targetChat.copy(messages = targetChat.messages.take(messageIndex))
            val otherChats = chatHistory.chat_history.filter { it.chat_id != chatId }

            chatHistory.copy(chat_history = otherChats + updatedChat) to updatedChat
        }

    /**
     * Store the re-uploaded attachments of [updatedMessages] (a snapshot taken before the upload)
     * on the messages with the same ids, both in `messages` and in the branching tree. Only the
     * attachments change: messages added or edited since the snapshot are kept.
     */
    fun updateChatWithNewAttachments(username: String, chatId: String, updatedMessages: List<Message>) {
        val attachmentsById = updatedMessages.filter { it.id.isNotBlank() }.associate { it.id to it.attachments }
        if (attachmentsById.isEmpty()) return
        // Only the provider ids are taken from the request's copy, onto the stored attachment
        // that is the same file. The request may be older than the stored message (a hash
        // recorded meanwhile) or carry this device's path of a file from the store: neither
        // may be written back.
        fun Message.withNewAttachments(): Message {
            val updated = attachmentsById[id] ?: return this
            val merged = attachments.map { stored ->
                updated.firstOrNull { sameFile(stored, it) }?.let { stored.withProviderIdsOf(it) } ?: stored
            }
            return if (merged == attachments) this else copy(attachments = merged)
        }
        try {
            updateChatHistory(username) { chatHistory ->
                chatHistory.copy(chat_history = chatHistory.chat_history.map { chat ->
                    if (chat.chat_id != chatId) return@map chat
                    chat.copy(
                        messages = chat.messages.map { it.withNewAttachments() },
                        messageNodes = chat.messageNodes.map { node ->
                            node.copy(variants = node.variants.map { variant ->
                                variant.copy(
                                    userMessage = variant.userMessage.withNewAttachments(),
                                    responses = variant.responses.map { it.withNewAttachments() }
                                )
                            })
                        }
                    )
                })
            }
        } catch (e: Exception) {
            AppLogger.e("[$TAG] Failed to update chat with new file IDs", e)
        }
    }

    fun exportChatHistory(username: String): String? {
        val chatHistory = loadChatHistory(username)
        val dir = downloadsDir ?: return null
        val exportFile = File(dir, "chat_history_${username}_${System.currentTimeMillis()}.json")

        return try {
            exportFile.writeText(json.encodeToString(chatHistory))
            exportFile.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Import chat history from raw JSON bytes. The JSON must conform to internal
     * UserChatHistory schema. All attachment references are stripped.
     */
    fun importChatHistoryJson(raw: ByteArray, targetUsername: String) {
        try {
            val text = raw.toString(Charsets.UTF_8)
            val imported = ChatStorageForm.expand(json.decodeFromString<UserChatHistory>(text))
            // Sanitize: drop attachments info (local and remote) for every message
            val sanitizedChats = imported.chat_history.map { chat ->
                val sanitizedMessages = chat.messages.map { msg ->
                    msg.copy(
                        attachments = emptyList()
                    )
                }
                chat.copy(messages = sanitizedMessages)
            }
            val sanitized = imported.copy(user_name = targetUsername, chat_history = sanitizedChats)
            saveChatHistory(targetUsername, sanitized)
        } catch (e: Exception) {
            // Ignore invalid import
        }
    }

    /**
     * Validates if JSON content represents a valid chat export.
     * Returns true if the JSON can be parsed as Chat or UserChatHistory.
     */
    fun validateChatJson(jsonContent: String): Boolean {
        return try {
            // Try parsing as a single Chat first
            json.decodeFromString<Chat>(jsonContent)
            true
        } catch (e: Exception) {
            try {
                // Try parsing as UserChatHistory
                json.decodeFromString<UserChatHistory>(jsonContent)
                true
            } catch (e2: Exception) {
                false
            }
        }
    }

    /**
     * Import a single chat from JSON content. Sanitizes attachments.
     * Returns the imported chat ID on success, null on failure.
     */
    fun importSingleChat(jsonContent: String, targetUsername: String): String? {
        return try {
            // Try parsing as a single Chat first
            val chat = try {
                ChatStorageForm.expand(json.decodeFromString<Chat>(jsonContent))
            } catch (e: Exception) {
                // If not a single chat, try as UserChatHistory and take first chat
                val history = json.decodeFromString<UserChatHistory>(jsonContent)
                history.chat_history.firstOrNull()?.let(ChatStorageForm::expand) ?: return null
            }

            // Sanitize: remove attachments
            val sanitizedMessages = chat.messages.map { msg ->
                msg.copy(attachments = emptyList())
            }
            val sanitizedChat = chat.copy(messages = sanitizedMessages)

            // Add the imported chat to history, under a fresh chat_id if that id is already taken
            // (duplicate chat_ids in one file would be merged into one chat by sync)
            modifyChatHistory(targetUsername) { currentHistory ->
                val chatToAdd = if (currentHistory.chat_history.any { it.chat_id == sanitizedChat.chat_id }) {
                    sanitizedChat.copy(chat_id = UUID.randomUUID().toString(), shareLink = "", shareId = "")
                } else {
                    sanitizedChat
                }
                currentHistory.copy(chat_history = currentHistory.chat_history + chatToAdd) to chatToAdd.chat_id
            }
        } catch (e: Exception) {
            AppLogger.e("[$TAG] Failed to import chat", e)
            null
        }
    }

    /**
     * Update the share link fields for a specific chat.
     * Pass empty strings to clear the link.
     */
    fun updateChatShareLink(username: String, chatId: String, shareLink: String, shareId: String): Chat? =
        updateChatHistory(username) { chatHistory ->
            chatHistory.copy(chat_history = chatHistory.chat_history.map { chat ->
                if (chat.chat_id == chatId) chat.copy(shareLink = shareLink, shareId = shareId) else chat
            })
        }.chat_history.find { it.chat_id == chatId }
}
