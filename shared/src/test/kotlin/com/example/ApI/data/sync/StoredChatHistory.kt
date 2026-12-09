package com.example.ApI.data.sync

import com.example.ApI.data.model.UserChatHistory
import com.example.ApI.data.repository.ChatFiles
import com.example.ApI.data.repository.ChatStorageForm
import com.example.ApI.util.JsonConfig
import java.io.File

/**
 * A user's whole chat history assembled from its stored files (one per chat + the groups file,
 * see [ChatFiles]) the way the app reads them: deleted chats left out, messages rebuilt from the
 * tree, chats in a missing group shown without one. Chats sorted by id (order is not content).
 */
object StoredChatHistory {
    private val json = JsonConfig.prettyPrint

    /** From [files] (file name → content) of [user]; null when there is no chat file nor groups file. */
    fun assemble(user: String, files: Map<String, String>): UserChatHistory? {
        val chatTexts = files.filterKeys { ChatFiles.isChatFile(it, user) }.values
        val groupsText = files[ChatFiles.groupsFileName(user)]
        if (chatTexts.isEmpty() && groupsText == null) return null
        fun read(text: String) = ChatStorageForm.expand(json.decodeFromString(UserChatHistory.serializer(), text))
        val groups = groupsText?.let { read(it).groups } ?: emptyList()
        val groupIds = groups.map { it.group_id }.toSet()
        val chats = chatTexts.flatMap { read(it).chat_history }
            .map { c -> if (c.group != null && c.group !in groupIds) c.copy(group = null) else c }
            .sortedBy { it.chat_id }
        return UserChatHistory(user, chats, groups)
    }

    /** The history of [user] on [server]. */
    fun onServer(server: FakeSyncServer, user: String): UserChatHistory? =
        assemble(user, server.filenames(user).filter { ChatFiles.isChatHistoryFile(it) }
            .associateWith { server.content(it, user)!! })

    /** The history of [user] in the data dir [dir] (its files, without splitting a legacy file). */
    fun inDir(dir: File, user: String): UserChatHistory? =
        assemble(user, (dir.listFiles() ?: emptyArray()).filter { it.isFile && ChatFiles.isChatHistoryFile(it.name) && !it.name.startsWith("chat_history_") }
            .associate { it.name to it.readText() })

    /** [history] as text, chats sorted by id, to compare two histories with SyncFileMerger.sameContent. */
    fun text(history: UserChatHistory): String =
        json.encodeToString(UserChatHistory.serializer(), history.copy(chat_history = history.chat_history.sortedBy { it.chat_id }))
}
