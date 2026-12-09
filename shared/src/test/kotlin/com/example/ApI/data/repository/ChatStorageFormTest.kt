package com.example.ApI.data.repository

import com.example.ApI.data.model.Chat
import com.example.ApI.data.model.Message
import com.example.ApI.data.model.MessageNode
import com.example.ApI.data.model.MessageVariant
import com.example.ApI.data.model.UserChatHistory
import com.example.ApI.data.sync.merge.SyncFileMerger
import com.example.ApI.util.JsonConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChatStorageFormTest {

    @TempDir
    lateinit var dir: File

    private val json = JsonConfig.prettyPrint

    private fun msg(id: String, role: String, text: String) = Message(id = id, role = role, text = text)

    /** Two nodes; the first has two variants and the path goes through the second one. */
    private fun branchingChat(): Chat {
        val v1a = MessageVariant("v1a", msg("u1a", "user", "first"), listOf(msg("a1a", "assistant", "reply a")), childNodeId = null)
        val v1b = MessageVariant("v1b", msg("u1b", "user", "first, edited"), listOf(msg("a1b", "assistant", "reply b")), childNodeId = "n2")
        val v2 = MessageVariant("v2", msg("u2", "user", "second"), listOf(msg("t2", "tool_call", ""), msg("a2", "assistant", "done")))
        val nodes = listOf(MessageNode("n1", null, listOf(v1a, v1b)), MessageNode("n2", "n1", listOf(v2)))
        val path = listOf("v1b", "v2")
        val messages = listOf(v1b.userMessage) + v1b.responses + listOf(v2.userMessage) + v2.responses
        return Chat(chat_id = "c1", preview_name = "branching", messages = messages, messageNodes = nodes, currentVariantPath = path)
    }

    private fun legacyChat() = Chat(
        chat_id = "c2", preview_name = "legacy",
        messages = listOf(msg("l1", "user", "old"), msg("l2", "assistant", "older"))
    )

    /** The stored chats, from their chat files, ordered by chat id. */
    private fun chatsOnDisk(): List<JsonObject> =
        ChatFiles.listChatFiles(dir, "u").flatMap { f -> json.parseToJsonElement(f.readText()).jsonObject.getValue("chat_history").jsonArray.map { it.jsonObject } }

    @Test
    fun `a branching chat is stored once and read back whole`() {
        val manager = ChatHistoryManager(dir, json)
        val history = UserChatHistory("u", listOf(branchingChat(), legacyChat()))
        manager.saveChatHistory("u", history)

        val (branching, legacy) = chatsOnDisk()
        assertFalse("messages" in branching, "a branching chat's derived messages are not stored")
        assertEquals(2, (legacy.getValue("messages") as JsonArray).size, "a legacy chat keeps its only copy")

        assertEquals(history, manager.loadChatHistory("u"))
    }

    @Test
    fun `messages that differ from the tree's path are stored as they are`() {
        val manager = ChatHistoryManager(dir, json)
        val edited = branchingChat().let { c -> c.copy(messages = c.messages.dropLast(1) + msg("x", "assistant", "flat-list only")) }
        manager.saveChatHistory("u", UserChatHistory("u", listOf(edited)))

        assertTrue("messages" in chatsOnDisk().single())
        assertEquals(edited, manager.loadChatHistory("u").chat_history.single())
    }

    @Test
    fun `a file written before the change (both copies) reads the same and is compacted on the next write`() {
        val history = UserChatHistory("u", listOf(branchingChat(), legacyChat()))
        val file = File(dir, "chat_history_u.json")
        file.writeText(json.encodeToString(history))  // the old form: messages stored too
        val manager = ChatHistoryManager(dir, json)

        assertEquals(history, manager.loadChatHistory("u"))

        manager.updateChatHistory("u") { it.copy(chat_history = it.chat_history.map { c -> c.copy(preview_name = c.preview_name + "!") }) }
        assertFalse("messages" in chatsOnDisk()[0])
        assertEquals(branchingChat().messages, manager.loadChatHistory("u").chat_history[0].messages)
    }

    @Test
    fun `a merge of old-form and compact copies keeps every message and writes the compact form`() {
        val old = json.encodeToString(UserChatHistory("u", listOf(branchingChat())))
        val compact = json.encodeToString(ChatStorageForm.compact(UserChatHistory("u", listOf(branchingChat().copy(preview_name = "renamed")))))
        val merged = assertNotNull(SyncFileMerger.tryMergeFile("chat_history_u.json", old, old, compact, json))

        val chat = json.parseToJsonElement(merged).jsonObject.getValue("chat_history").jsonArray.single().jsonObject
        assertFalse("messages" in chat)
        val read = ChatStorageForm.expand(json.decodeFromString(UserChatHistory.serializer(), merged)).chat_history.single()
        assertEquals("renamed", read.preview_name)
        // The merge stamps node/variant ids on the messages: compare which messages they are
        assertEquals(branchingChat().messages.map { it.id to it.text }, read.messages.map { it.id to it.text })
        assertTrue(SyncFileMerger.sameContent("chat_history_u.json", old, json.encodeToString(ChatStorageForm.compact(UserChatHistory("u", listOf(branchingChat())))), json))
    }
}
