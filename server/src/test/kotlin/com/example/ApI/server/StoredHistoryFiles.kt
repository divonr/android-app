package com.example.ApI.server

import com.example.ApI.data.model.UserChatHistory
import com.example.ApI.data.repository.ChatFiles
import com.example.ApI.data.repository.ChatStorageForm
import com.example.ApI.util.JsonConfig
import java.io.File

/**
 * A user's chat history as stored: one file per chat + the groups file ([ChatFiles]), in a data
 * dir or on the fake sync server, read the way the app reads it.
 */
object StoredHistoryFiles {
    private val json = JsonConfig.prettyPrint

    /** From [files] (name → content) of [user]; null when there is no chat file nor groups file. */
    fun assemble(user: String, files: Map<String, String>): UserChatHistory? {
        val chatTexts = files.filterKeys { ChatFiles.isChatFile(it, user) }.toSortedMap().values
        val groupsText = files[ChatFiles.groupsFileName(user)]
        if (chatTexts.isEmpty() && groupsText == null) return null
        fun read(text: String) = ChatStorageForm.expand(json.decodeFromString(UserChatHistory.serializer(), text))
        return UserChatHistory(user, chatTexts.flatMap { read(it).chat_history }, groupsText?.let { read(it).groups } ?: emptyList())
    }

    private fun filesIn(llmData: File, user: String): Map<String, String> =
        (llmData.listFiles() ?: emptyArray())
            .filter { it.isFile && (ChatFiles.isChatFile(it.name, user) || it.name == ChatFiles.groupsFileName(user)) }
            .associate { it.name to it.readText() }

    private fun filesOn(fake: FakeCasSyncServer, user: String): Map<String, String> =
        fake.filenames(user).filter { ChatFiles.isChatFile(it, user) || it == ChatFiles.groupsFileName(user) }
            .associateWith { fake.content(user, it)!! }

    /** The history of [user] in the `llm_data` dir [llmData] (null: none stored). */
    fun inDir(llmData: File, user: String): UserChatHistory? = assemble(user, filesIn(llmData, user))

    /** Every stored file of [user]'s history in [llmData], as one text. */
    fun text(llmData: File, user: String): String = filesIn(llmData, user).toSortedMap().values.joinToString("\n")

    /** The history of [user] on [fake] (null: none). */
    fun onFake(fake: FakeCasSyncServer, user: String): UserChatHistory? = assemble(user, filesOn(fake, user))

    /** Every file of [user]'s history on [fake], as one text. */
    fun fakeText(fake: FakeCasSyncServer, user: String): String = filesOn(fake, user).toSortedMap().values.joinToString("\n")

    /** Wait until [fakeText] satisfies [predicate] (null: timed out). */
    fun awaitFakeText(fake: FakeCasSyncServer, user: String, timeoutMs: Long = 10_000, predicate: (String) -> Boolean): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            fakeText(fake, user).let { if (predicate(it)) return it }
            Thread.sleep(25)
        }
        return null
    }
}
