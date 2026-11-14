/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.questvision.camera.telegram

import com.questvision.camera.ai.AssessmentIssue
import com.questvision.camera.ai.FramingHint
import com.questvision.camera.settings.AiSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** No two tips closer than this. */
internal const val FRAMING_MIN_INTERVAL_MS = 20_000L

/** The same tip again only after this long (it is still the problem). */
internal const val FRAMING_REPEAT_MS = 30_000L

/** Why automatic sending stopped, told to the user on Telegram. */
enum class SendingPause {
    DAILY_LIMIT,
    API_ERROR,
    CONNECTION,
    UNKNOWN_COST,
    NO_KEY,

    /** The phone is overheating: monitoring was paused. */
    DEVICE_HOT,

    /** The battery is low and not charging: monitoring was paused. */
    BATTERY_LOW,
}

/**
 * Short status messages for the user at the computer while monitoring: framing tips, questions that
 * were seen but not sent (and why), and pauses. A seam so the camera screen can be tested.
 */
interface FramingHints {
    /** [hint] is the problem now; null: the last photo was fine (the next problem is sent right away). */
    fun report(hint: FramingHint?)

    /** Question [number] was captured but not sent because of [issue]; [hint] says how to fix the framing. */
    fun reportNotSent(
        number: Int,
        issue: AssessmentIssue,
        hint: FramingHint?,
    ) = report(hint)

    /** Automatic sending (or monitoring) stopped because of [reason]. */
    fun reportPaused(reason: SendingPause) = Unit

    companion object {
        val None =
            object : FramingHints {
                override fun report(hint: FramingHint?) = Unit
            }
    }
}

/**
 * Sends the status messages to the user's Telegram chat while Telegram is on: "Questão 1: não enviada
 * — cortada na foto", "envio pausado — limite diário", and, with the tips switched on, framing tips
 * ("Enquadramento / vire ← esquerda"). At most one every [FRAMING_MIN_INTERVAL_MS] (pauses always go),
 * the same one at most every [FRAMING_REPEAT_MS]. Only these words leave the phone, never what is on
 * the screen. A failed message is dropped (the next problem sends another).
 */
@Singleton
class TelegramFramingHints internal constructor(
    private val tokens: TelegramTokenSource,
    private val api: TelegramApi,
    private val settings: AiSettingsStore,
    private val texts: TelegramTexts,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) : FramingHints {
    @Inject
    constructor(
        tokens: TelegramTokenSource,
        api: TelegramApi,
        settings: AiSettingsStore,
        texts: TelegramTexts,
    ) : this(tokens, api, settings, texts, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    private val mutex = Mutex()
    private var lastKey: String? = null
    private var lastSentAt = Long.MIN_VALUE

    override fun report(hint: FramingHint?) {
        if (hint == null) {
            scope.launch { mutex.withLock { lastKey = null } }
            return
        }
        val config = settings.load()
        val chatId = config.telegramChatId
        if (!config.telegramEnabled || !config.telegramFramingHints || chatId == null) return
        scope.launch { send("tip:$hint", texts.framing(hint), chatId) }
    }

    override fun reportNotSent(
        number: Int,
        issue: AssessmentIssue,
        hint: FramingHint?,
    ) {
        val config = settings.load()
        val chatId = config.telegramChatId
        if (!config.telegramEnabled || chatId == null) return
        val tip = hint?.takeIf { config.telegramFramingHints }?.let { "\n" + texts.framing(it) }.orEmpty()
        scope.launch { send("notSent:$number:$issue", texts.notSent(number, issue) + tip, chatId) }
    }

    override fun reportPaused(reason: SendingPause) {
        val config = settings.load()
        val chatId = config.telegramChatId
        if (!config.telegramEnabled || chatId == null) return
        scope.launch { send("paused:$reason", texts.paused(reason), chatId, urgent = true) }
    }

    internal suspend fun send(
        key: String,
        text: String,
        chatId: Long,
        urgent: Boolean = false,
    ): Boolean =
        mutex.withLock {
            val now = clock()
            val sinceLast = if (lastSentAt == Long.MIN_VALUE) Long.MAX_VALUE else now - lastSentAt
            if (!urgent && sinceLast < FRAMING_MIN_INTERVAL_MS) return false
            if (key == lastKey && sinceLast < FRAMING_REPEAT_MS) return false
            lastKey = key
            lastSentAt = now
            tokens.useToken { api.sendMessage(it, chatId, text) } is TelegramSendResult.Sent
        }
}
