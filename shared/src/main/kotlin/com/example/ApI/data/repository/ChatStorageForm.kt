package com.example.ApI.data.repository

import com.example.ApI.data.model.Chat
import com.example.ApI.data.model.Message
import com.example.ApI.data.model.MessageVariant
import com.example.ApI.data.model.UserChatHistory

/**
 * The form a chat takes in a stored chat history file, which is not the form the app works with.
 *
 * A branching chat's `messages` are the messages along `currentVariantPath`, and every one of
 * them is also in `messageNodes`, so storing both stored each message twice. On disk a branching
 * chat has no `messages` ([compact]); they are rebuilt from the tree when the file is read
 * ([expand]), so everything above the storage layer still sees them. A legacy chat (no nodes)
 * keeps its messages, which are its only copy. A file written before this change (both copies)
 * still reads as it is.
 */
object ChatStorageForm {

    /**
     * [chat] as stored: a branching chat without its `messages` when they are exactly the ones
     * its tree gives ([expand] restores them as they are). Messages that differ (a change made
     * to the flat list only, by a fallback path) are stored as before, so nothing is lost.
     */
    fun compact(chat: Chat): Chat =
        if (chat.messageNodes.isNotEmpty() && chat.messages.isNotEmpty() && chat.messages == pathMessages(chat)) {
            chat.copy(messages = emptyList())
        } else chat

    /** [chat] as read: a branching chat stored without `messages` gets them back from its tree. */
    fun expand(chat: Chat): Chat =
        if (chat.messageNodes.isNotEmpty() && chat.messages.isEmpty()) chat.copy(messages = pathMessages(chat)) else chat

    /** The messages along the chat's `currentVariantPath` (user message + responses of each variant). */
    private fun pathMessages(chat: Chat): List<Message> {
        val variants = HashMap<String, MessageVariant>()
        chat.messageNodes.forEach { node -> node.variants.forEach { variants[it.variantId] = it } }
        return chat.currentVariantPath.flatMap { id -> variants[id]?.allMessages ?: emptyList() }
    }

    fun compact(history: UserChatHistory): UserChatHistory =
        history.copy(chat_history = history.chat_history.map(::compact))

    fun expand(history: UserChatHistory): UserChatHistory =
        history.copy(chat_history = history.chat_history.map(::expand))
}
