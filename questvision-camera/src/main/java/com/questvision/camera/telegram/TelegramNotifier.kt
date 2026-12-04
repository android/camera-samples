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

import com.questvision.camera.ai.AiAnswer
import com.questvision.camera.ai.AnswerType
import com.questvision.camera.ai.CaptureQuality
import com.questvision.camera.ai.storedAiAnswer
import com.questvision.camera.data.QuestionEntity
import com.questvision.camera.data.QuestionRepository
import com.questvision.camera.data.TelegramStatus
import com.questvision.camera.settings.AiSettingsStore
import com.questvision.camera.settings.AndroidKeystoreSecretCipher
import com.questvision.camera.settings.SecretCipher
import com.questvision.camera.settings.TELEGRAM_KEY_ALIAS
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/** Waits before sending again a Telegram message that may not have arrived. */
private val RETRY_DELAYS_MS = listOf(5_000L, 20_000L)

private val RETRYABLE = setOf(TelegramError.NETWORK, TelegramError.RATE_LIMIT, TelegramError.SERVER)

/** "Resend to Telegram" for an answer whose delivery failed or got no reply; a seam for the analysis panel. */
interface TelegramResend {
    suspend fun resend(questionId: String): TelegramStatus?

    companion object {
        val None =
            object : TelegramResend {
                override suspend fun resend(questionId: String): TelegramStatus? = null
            }
    }
}

/** Told about every answer the AI analysis stores (manual or automatic). */
fun interface AnswerListener {
    fun onAnswered(questionId: String)

    companion object {
        val None = AnswerListener { }
    }
}

/** The last delivery, for the settings screen: no text, only what happened. */
data class TelegramDelivery(
    val questionNumber: Int?,
    val status: TelegramStatus,
    val error: TelegramError? = null,
    val at: Long,
)

/**
 * Sends each new answer to the user's Telegram chat, when enabled. Guarantees: at most one message
 * per question, ever (an atomic claim in SQLite, kept across restarts); one at a time; a failure or a
 * lost reply is recorded and never resent automatically; answers stored before Telegram was enabled
 * are never sent. Only the question number, the letter and the alternative's text leave the phone.
 */
@Singleton
class TelegramNotifier internal constructor(
    private val questions: QuestionRepository,
    private val tokens: TelegramTokenSource,
    private val api: TelegramApi,
    private val settings: AiSettingsStore,
    private val texts: TelegramTexts,
    private val scope: CoroutineScope,
    private val photos: CapturePhotos = CapturePhotos.None,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis,
) : AnswerListener,
    TelegramResend {
    @Inject
    constructor(
        questions: QuestionRepository,
        tokens: TelegramTokenSource,
        api: TelegramApi,
        settings: AiSettingsStore,
        texts: TelegramTexts,
        photos: CapturePhotos,
    ) : this(questions, tokens, api, settings, texts, CoroutineScope(SupervisorJob() + Dispatchers.IO), photos)

    private val mutex = Mutex()

    // When the last "no question" photo went, and the last photo of a bad capture (by question and
    // verdict): the camera takes one every 10 s, the chat gets at most one per [PHOTO_REPEAT_MS].
    private var noQuestionSentAt: Long? = null
    private val badPhotoSentAt = HashMap<String, Long>()

    private val _lastDelivery = MutableStateFlow<TelegramDelivery?>(null)
    val lastDelivery: StateFlow<TelegramDelivery?> = _lastDelivery.asStateFlow()

    override fun onAnswered(questionId: String) {
        val config = settings.load()
        if (!config.telegramEnabled || config.telegramChatId == null) return
        scope.launch { deliver(questionId) }
    }

    /**
     * Sends [questionId]'s answer once; returns how it ended, or null when nothing was sent (also when
     * the session already delivered the same answer to the same question, see [repeatsDelivered]).
     */
    internal suspend fun deliver(questionId: String): TelegramStatus? = send(questionId, skipRepeat = true) { questions.claimTelegram(it) }

    /** The user asked to send again an answer that failed or got no reply (it may arrive twice). */
    override suspend fun resend(questionId: String): TelegramStatus? = send(questionId) { questions.reclaimTelegram(it) }

    private suspend fun send(
        questionId: String,
        skipRepeat: Boolean = false,
        claim: suspend (String) -> Boolean,
    ): TelegramStatus? =
        mutex.withLock {
            val config = settings.load()
            val chatId = config.telegramChatId
            if (!config.telegramEnabled || chatId == null) return null
            val question = questions.question(questionId) ?: return null
            val answer = storedAiAnswer(question.aiResponse) ?: return null
            val kind = messageKind(answer)
            val now = clock()
            val photoKey = "${answer.statementKey.orEmpty()}|${answer.capture?.wire}"
            if (skipRepeat) {
                val repeated =
                    when (kind) {
                        MessageKind.ANSWER -> repeatsDelivered(question, answer)
                        MessageKind.BAD_PHOTO -> badPhotoSentAt[photoKey]?.let { now - it in 0 until PHOTO_REPEAT_MS } == true
                        MessageKind.NO_QUESTION -> noQuestionSentAt?.let { now - it in 0 until PHOTO_REPEAT_MS } == true
                    }
                if (repeated) return null
            }
            if (!claim(questionId)) return null
            val text =
                if (kind == MessageKind.NO_QUESTION) {
                    answer.captureTip?.let { texts.withTip(texts.noQuestion, it) } ?: texts.noQuestion
                } else {
                    telegramText(answer, question.questionNumber, question.ocrText, texts)
                }
            // What the camera saw goes along whenever the photo is the problem.
            val photo = if (kind == MessageKind.ANSWER) null else photos.preview(questions.fileOf(question))
            when (kind) {
                MessageKind.ANSWER -> Unit
                MessageKind.BAD_PHOTO -> badPhotoSentAt[photoKey] = now
                MessageKind.NO_QUESTION -> noQuestionSentAt = now
            }
            val result = sendWithRetries(chatId, text, photo)
            val (status, error) =
                when (result) {
                    null -> {
                        TelegramStatus.FAILED to null
                    }

                    is TelegramSendResult.Sent -> {
                        TelegramStatus.SENT to null
                    }

                    is TelegramSendResult.Failed -> {
                        (
                            if (result.error ==
                                TelegramError.NETWORK
                            ) {
                                TelegramStatus.UNKNOWN
                            } else {
                                TelegramStatus.FAILED
                            }
                        ) to
                            result.error
                    }
                }
            withContext(NonCancellable) { questions.finishTelegram(questionId, status) }
            _lastDelivery.value = TelegramDelivery(answer.questionNumber ?: question.questionNumber, status, error, clock())
            status
        }

    /**
     * Whether this session already delivered [answer] to the same question: the same statement as the
     * AI read it (its first words, not the number, which can repeat or be misread) and the same
     * verdict. A different answer to it is news, so it still goes.
     */
    private suspend fun repeatsDelivered(
        question: QuestionEntity,
        answer: AiAnswer,
    ): Boolean {
        val session = question.sessionId ?: return false
        val key = answer.statementKey ?: return false
        return questions.questionsInSession(session).any { other ->
            other.id != question.id &&
                other.telegramStatus == TelegramStatus.SENT &&
                storedAiAnswer(other.aiResponse)?.let { it.statementKey == key && it.type == answer.type && it.answer == answer.answer } ==
                true
        }
    }

    /**
     * A message that may not have arrived (connection, rate limit, server) is tried again after
     * [RETRY_DELAYS_MS]: a duplicate costs nothing, a lost answer does. A rejected one (token, chat)
     * isn't. Null when no token is stored.
     */
    private suspend fun sendWithRetries(
        chatId: Long,
        text: String,
        photo: ByteArray? = null,
    ): TelegramSendResult? {
        suspend fun once() =
            tokens.useToken { token ->
                if (photo != null) api.sendPhoto(token, chatId, photo, text) else api.sendMessage(token, chatId, text)
            }
        var result = once() ?: return null
        for (wait in RETRY_DELAYS_MS) {
            if (result !is TelegramSendResult.Failed || result.error !in RETRYABLE) break
            pause(wait)
            result = once() ?: return null
        }
        return result
    }

    /** The user's test message; null when no token is stored. */
    suspend fun sendTest(chatId: Long): TelegramSendResult? = tokens.useToken { api.sendMessage(it, chatId, texts.test) }

    /** Finds the chat from the user's latest message to the bot; null when no token is stored. */
    suspend fun findChat(): TelegramChatResult? = tokens.useToken { api.latestPrivateChat(it) }
}

/** The same photo message (no question, or the same bad capture) at most this often. */
internal const val PHOTO_REPEAT_MS = 60_000L

/** What a stored answer becomes on Telegram. */
internal enum class MessageKind {
    /** The answer, as text. */
    ANSWER,

    /** The question is there but cut, blurred, covered or under glare (or unreadable): tip and photo. */
    BAD_PHOTO,

    /** No question in the photo: a notice and the photo, so the user sees what the camera sees. */
    NO_QUESTION,
}

internal fun messageKind(answer: AiAnswer): MessageKind =
    when {
        answer.capture == CaptureQuality.NO_QUESTION -> MessageKind.NO_QUESTION
        answer.capture != null && answer.capture != CaptureQuality.OK -> MessageKind.BAD_PHOTO
        answer.type == AnswerType.CANNOT_DETERMINE -> MessageKind.BAD_PHOTO
        else -> MessageKind.ANSWER
    }

@Module
@InstallIn(SingletonComponent::class)
internal abstract class TelegramModule {
    @Binds
    abstract fun bindTelegramApi(client: TelegramClient): TelegramApi

    @Binds
    abstract fun bindTokenSource(repository: TelegramTokenRepository): TelegramTokenSource

    @Binds
    abstract fun bindTexts(texts: ResourceTelegramTexts): TelegramTexts

    @Binds
    abstract fun bindAnswerListener(notifier: TelegramNotifier): AnswerListener

    @Binds
    abstract fun bindFramingHints(hints: TelegramFramingHints): FramingHints

    @Binds
    abstract fun bindResend(notifier: TelegramNotifier): TelegramResend

    @Binds
    abstract fun bindCapturePhotos(photos: JpegCapturePhotos): CapturePhotos

    companion object {
        @Provides
        @Singleton
        @Named(TELEGRAM_CIPHER)
        fun provideTelegramCipher(): SecretCipher = AndroidKeystoreSecretCipher(TELEGRAM_KEY_ALIAS)
    }
}
