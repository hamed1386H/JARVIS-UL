package com.chtai.assistant

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import java.io.File

/** Optional offline LiteRT-LM engine. Loading and inference must run off the UI thread. */
class JarvisLiteRtLmEngine(context: Context) {
    private val app = context.applicationContext
    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private val lock = Any()

    fun isLoaded(): Boolean = synchronized(lock) { engine != null && conversation != null }

    fun load(modelFile: File) = synchronized(lock) {
        require(modelFile.exists() && modelFile.isFile && modelFile.length() > 100_000_000L) {
            "فایل مدل LiteRT-LM معتبر یا کامل نیست."
        }
        unloadLocked()
        val created = Engine(EngineConfig(
            modelPath = modelFile.absolutePath,
            backend = Backend.CPU(),
            cacheDir = app.cacheDir.absolutePath
        ))
        try {
            created.initialize()
            val chat = created.createConversation(
                ConversationConfig(systemInstruction = Contents.of(
                    "You are JARVIS, a helpful Persian-first Android assistant. Reply in Persian unless asked otherwise. Never claim phone actions were completed unless the app confirms them. Do not expose private information."
                ))
            )
            engine = created
            conversation = chat
        } catch (e: Exception) {
            try { created.close() } catch (_: Exception) { }
            throw e
        }
    }

    fun ask(prompt: String): String = synchronized(lock) {
        val chat = conversation ?: throw IllegalStateException("مدل LiteRT-LM هنوز بارگذاری نشده است.")
        val answer = chat.sendMessage(prompt.take(12000)).text.trim()
        if (answer.isBlank()) throw IllegalStateException("مدل LiteRT-LM پاسخ خالی برگرداند.")
        answer.take(10000)
    }

    fun unload() = synchronized(lock) { unloadLocked() }

    private fun unloadLocked() {
        try { conversation?.close() } catch (_: Exception) { }
        conversation = null
        try { engine?.close() } catch (_: Exception) { }
        engine = null
    }
}
