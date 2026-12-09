package com.example.ApI.data.repository

import com.example.ApI.data.model.Chat
import com.example.ApI.data.model.ChatGroup
import com.example.ApI.data.model.Message
import com.example.ApI.data.model.UserChatHistory
import com.example.ApI.util.FileStamp
import com.example.ApI.util.JsonConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatFilesTest {

    @TempDir
    lateinit var dir: File

    private val json = JsonConfig.prettyPrint
    private val written = mutableListOf<String>()
    private fun manager() = ChatHistoryManager(dir, json) { f -> synchronized(written) { written.add(f.name) } }

    private fun msg(id: String, role: String, text: String, time: String) = Message(id = id, role = role, text = text, datetime = time)

    private fun chat(id: String, time: String, group: String? = null) = Chat(
        chat_id = id, preview_name = "chat $id", group = group,
        messages = listOf(msg("$id-q", "user", "question $id", time), msg("$id-a", "assistant", "answer $id", time))
    )

    private fun names() = dir.list()!!.filter { !it.startsWith("sync") }.sorted()

    private fun chatsIn(file: File) = json.parseToJsonElement(file.readText()).jsonObject.getValue("chat_history").jsonArray

    @Test
    fun `file names`() {
        assertEquals("chat_ab-12.u_x.json", ChatFiles.chatFileName("u_x", "ab-12"))
        assertTrue(ChatFiles.isChatFile("chat_ab-12.u_x.json", "u_x"))
        assertFalse(ChatFiles.isChatFile("chat_ab-12.u_x.json", "x"), "another user's suffix")
        assertFalse(ChatFiles.isChatFile("chat_groups_u_x.json", "u_x"))
        assertFalse(ChatFiles.isChatFile("chat_history_u_x.json", "u_x"))
        assertEquals("u_x", ChatFiles.chatFileUser("chat_ab-12.u_x.json"))
        assertNull(ChatFiles.chatFileUser("chat_groups_u_x.json"))
        val odd = ChatFiles.chatFileName("u", "id with spaces/and.dots")
        assertTrue(ChatFiles.isChatFile(odd, "u"), odd)
        assertEquals(odd, ChatFiles.chatFileName("u", "id with spaces/and.dots"))
        // One lock for every file of a user's history
        assertEquals(
            com.example.ApI.util.FileLocks.lockFor(File(dir, "chat_history_u.json")),
            com.example.ApI.util.FileLocks.lockFor(File(dir, ChatFiles.chatFileName("u", "c1")))
        )
        assertEquals(
            com.example.ApI.util.FileLocks.lockFor(File(dir, "chat_history_u.json")),
            com.example.ApI.util.FileLocks.lockFor(File(dir, "chat_groups_u.json"))
        )
    }

    @Test
    fun `each chat has its own file and the groups theirs`() {
        val m = manager()
        val history = UserChatHistory("u", listOf(chat("c1", "2026-01-01T00:00:00Z", group = "g"), chat("c2", "2026-01-02T00:00:00Z")),
            listOf(ChatGroup(group_id = "g", group_name = "G")))
        m.saveChatHistory("u", history)

        assertEquals(listOf("chat_c1.u.json", "chat_c2.u.json", "chat_groups_u.json"), names())
        assertEquals(1, chatsIn(File(dir, "chat_c1.u.json")).size)
        assertEquals(history, m.loadChatHistory("u"))
        assertEquals(history, manager().loadChatHistory("u"), "read back by another instance (no cache)")
    }

    @Test
    fun `a change to one chat writes only that chat's file`() {
        val m = manager()
        m.saveChatHistory("u", UserChatHistory("u", listOf(chat("c1", "2026-01-01T00:00:00Z"), chat("c2", "2026-01-02T00:00:00Z"))))
        val c2Before = FileStamp.of(File(dir, "chat_c2.u.json"))
        written.clear()

        m.updateChatHistory("u") { h -> h.copy(chat_history = h.chat_history.map { if (it.chat_id == "c1") it.copy(preview_name = "renamed") else it }) }

        assertEquals(listOf("chat_c1.u.json"), written)
        assertEquals(c2Before, FileStamp.of(File(dir, "chat_c2.u.json")))
        assertEquals("renamed", m.loadChatHistory("u").chat_history.first { it.chat_id == "c1" }.preview_name)
        written.clear()
        m.updateChatHistory("u") { it }
        assertTrue(written.isEmpty(), "an unchanged history writes nothing")
    }

    @Test
    fun `a deleted chat leaves a file with no chat, so the deletion syncs`() {
        val m = manager()
        m.saveChatHistory("u", UserChatHistory("u", listOf(chat("c1", "2026-01-01T00:00:00Z"), chat("c2", "2026-01-02T00:00:00Z"))))
        written.clear()
        m.deleteChat("u", "c1")

        assertEquals(listOf("chat_c1.u.json"), written)
        assertEquals(0, chatsIn(File(dir, "chat_c1.u.json")).size)
        assertEquals(listOf("c2"), m.loadChatHistory("u").chat_history.map { it.chat_id })
        assertEquals(listOf("c2"), manager().loadChatHistory("u").chat_history.map { it.chat_id })
    }

    @Test
    fun `the legacy single file is split on first read and kept aside`() {
        val history = UserChatHistory("u", listOf(chat("c1", "2026-01-01T00:00:00Z", group = "g"), chat("c2", "2026-01-02T00:00:00Z")),
            listOf(ChatGroup(group_id = "g", group_name = "G")))
        val legacyText = json.encodeToString(history)
        File(dir, "chat_history_u.json").writeText(legacyText)

        val m = manager()
        assertEquals(history, m.loadChatHistory("u"))
        assertEquals(listOf("chat_c1.u.json", "chat_c2.u.json", "chat_groups_u.json", "chat_history_u.json.pre-split"), names())
        assertEquals(legacyText, File(dir, "chat_history_u.json.pre-split").readText())
        assertEquals(setOf("chat_c1.u.json", "chat_c2.u.json", "chat_groups_u.json"), written.toSet(), "the new files go to sync")
        assertEquals(history, manager().loadChatHistory("u"))
    }

    @Test
    fun `a legacy file that comes back is united with the chat files, never replacing them`() {
        val m = manager()
        m.saveChatHistory("u", UserChatHistory("u", listOf(chat("c1", "2026-01-01T00:00:00Z"))))
        m.updateChatHistory("u") { h -> h.copy(chat_history = h.chat_history.map { it.copy(preview_name = "newer") }) }
        // An older copy of the single file (e.g. moved in by a sign-in) with another chat
        File(dir, "chat_history_u.json").writeText(json.encodeToString(
            UserChatHistory("u", listOf(chat("c1", "2026-01-01T00:00:00Z"), chat("c3", "2026-01-03T00:00:00Z")))
        ))

        val loaded = m.loadChatHistory("u").chat_history
        assertEquals(listOf("c1", "c3"), loaded.map { it.chat_id })
        assertEquals("newer", loaded.first().preview_name)
        assertFalse(File(dir, "chat_history_u.json").exists())
        assertTrue(File(dir, "chat_history_u.json.pre-split").exists())
    }

    @Test
    fun `a chat in a group this device lacks shows without it and keeps it when changed`() {
        val m = manager()
        m.saveChatHistory("u", UserChatHistory("u", listOf(chat("c1", "2026-01-01T00:00:00Z")), listOf(ChatGroup(group_id = "g", group_name = "G"))))
        // The chat's file says group "g2", whose groups file has not arrived
        File(dir, "chat_c1.u.json").writeText(json.encodeToString(UserChatHistory("u", listOf(chat("c1", "2026-01-01T00:00:00Z", group = "g2")))))

        assertNull(m.loadChatHistory("u").chat_history.single().group)
        m.updateChatHistory("u") { h -> h.copy(chat_history = h.chat_history.map { it.copy(preview_name = "renamed") }) }
        val stored = json.decodeFromString(UserChatHistory.serializer(), File(dir, "chat_c1.u.json").readText()).chat_history.single()
        assertEquals("g2", stored.group)
        assertEquals("renamed", stored.preview_name)

        // Moving it into a group that exists replaces it
        m.updateChatHistory("u") { h -> h.copy(chat_history = h.chat_history.map { it.copy(group = "g") }) }
        assertEquals("g", m.loadChatHistory("u").chat_history.single().group)
    }

    @Test
    fun `chats are ordered by activity, a chat with no messages last`() {
        val m = manager()
        m.saveChatHistory("u", UserChatHistory("u", listOf(
            Chat(chat_id = "new", preview_name = "new"),
            chat("old", "2026-01-01T00:00:00Z"),
            chat("recent", "2026-03-01T00:00:00Z"),
            chat("middle", "2026-02-01T00:00:00Z")
        )))
        assertEquals(listOf("old", "middle", "recent", "new"), manager().loadChatHistory("u").chat_history.map { it.chat_id })
    }

    @Test
    fun `an unreadable chat file is kept aside and left out, the others still load`() {
        val m = manager()
        m.saveChatHistory("u", UserChatHistory("u", listOf(chat("c1", "2026-01-01T00:00:00Z"), chat("c2", "2026-01-02T00:00:00Z"))))
        File(dir, "chat_c1.u.json").writeText("{ not json")

        assertEquals(listOf("c2"), manager().loadChatHistory("u").chat_history.map { it.chat_id })
        assertTrue(dir.list()!!.any { it.startsWith("chat_c1.u.json.corrupt-") })
        assertTrue(com.example.ApI.util.SyncHolds.isHeld(File(dir, "chat_c1.u.json")))
        assertNotEquals(0, File(dir, "chat_c2.u.json").length())
    }
}
