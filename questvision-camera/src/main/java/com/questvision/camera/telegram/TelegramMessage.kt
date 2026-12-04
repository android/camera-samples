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

import android.content.Context
import com.questvision.camera.R
import com.questvision.camera.ai.AiAnswer
import com.questvision.camera.ai.AnswerType
import com.questvision.camera.ai.AssessmentIssue
import com.questvision.camera.ai.CaptureQuality
import com.questvision.camera.ai.FramingHint
import com.questvision.camera.ai.alternativeText
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** The words of the Telegram message, from the app's string resources (a seam for tests). */
interface TelegramTexts {
    fun numbered(
        number: Int,
        body: String,
    ): String

    fun unnumbered(body: String): String

    fun needsReview(message: String): String

    /** The message, then the AI's tip about the photo on its own line ("Dica: aproxime o celular"). */
    fun withTip(
        message: String,
        tip: String,
    ): String = message + "\n" + tip

    val noneCorrect: String
    val cannotDetermine: String
    val test: String

    /** "Nenhuma questão na foto". */
    val noQuestion: String

    /** "Enquadramento" on the first line, the short tip on the second. */
    fun framing(hint: FramingHint): String

    /** "Questão 1: não enviada — cortada na foto". */
    fun notSent(
        number: Int,
        issue: AssessmentIssue,
    ): String

    /** "QuestVision: envio pausado — limite diário atingido…". */
    fun paused(reason: SendingPause): String
}

class ResourceTelegramTexts
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) : TelegramTexts {
        override fun numbered(
            number: Int,
            body: String,
        ) = context.getString(R.string.questvision_telegram_numbered, number, body)

        override fun unnumbered(body: String) = context.getString(R.string.questvision_telegram_unnumbered, body)

        override fun needsReview(message: String) = context.getString(R.string.questvision_telegram_needs_review, message)

        override fun withTip(
            message: String,
            tip: String,
        ) = context.getString(R.string.questvision_telegram_with_tip, message, tip)

        override val noneCorrect: String get() = context.getString(R.string.questvision_telegram_none_correct)
        override val cannotDetermine: String get() = context.getString(R.string.questvision_telegram_cannot_determine)
        override val test: String get() = context.getString(R.string.questvision_telegram_test)
        override val noQuestion: String get() = context.getString(R.string.questvision_telegram_no_question)

        override fun framing(hint: FramingHint): String {
            val tip =
                when (hint) {
                    FramingHint.LEFT -> R.string.questvision_framing_left
                    FramingHint.RIGHT -> R.string.questvision_framing_right
                    FramingHint.UP -> R.string.questvision_framing_up
                    FramingHint.DOWN -> R.string.questvision_framing_down
                    FramingHint.FARTHER -> R.string.questvision_framing_farther
                    FramingHint.CLOSER -> R.string.questvision_framing_closer
                    FramingHint.NO_QUESTION -> R.string.questvision_framing_no_question
                    FramingHint.BLURRY -> R.string.questvision_framing_blurry
                    FramingHint.UNSTABLE -> R.string.questvision_framing_unstable
                }
            return context.getString(R.string.questvision_framing_title) + "\n" + context.getString(tip)
        }

        override fun notSent(
            number: Int,
            issue: AssessmentIssue,
        ): String {
            val why =
                when (issue) {
                    AssessmentIssue.POSSIBLY_CUT -> R.string.questvision_not_sent_cut
                    AssessmentIssue.NO_ALTERNATIVES -> R.string.questvision_not_sent_no_alternatives
                    AssessmentIssue.ALTERNATIVES_OUT_OF_SEQUENCE -> R.string.questvision_not_sent_sequence
                    AssessmentIssue.LOW_CONFIDENCE -> R.string.questvision_not_sent_illegible
                    AssessmentIssue.NO_STATEMENT -> R.string.questvision_not_sent_no_statement
                    AssessmentIssue.NO_QUESTION_START -> R.string.questvision_not_sent_no_start
                }
            return context.getString(R.string.questvision_not_sent, number, context.getString(why))
        }

        override fun paused(reason: SendingPause): String {
            val why =
                when (reason) {
                    SendingPause.DAILY_LIMIT -> R.string.questvision_paused_daily_limit
                    SendingPause.API_ERROR -> R.string.questvision_paused_api_error
                    SendingPause.CONNECTION -> R.string.questvision_paused_connection
                    SendingPause.UNKNOWN_COST -> R.string.questvision_paused_unknown_cost
                    SendingPause.NO_KEY -> R.string.questvision_paused_no_key
                    SendingPause.DEVICE_HOT -> R.string.questvision_paused_device_hot
                    SendingPause.BATTERY_LOW -> R.string.questvision_paused_battery_low
                }
            return context.getString(why)
        }
    }

/**
 * The message for [answer]: the question number, the letter and the alternative's text (e.g.
 * "Questão 2: D) GROUP BY"), as the AI read it or else as the OCR did; a short answer as is. When the
 * AI found a problem with the photo, its tip follows on a line of its own. Never the statement or
 * the explanation.
 */
fun telegramText(
    answer: AiAnswer,
    questionNumber: Int?,
    ocrText: String?,
    texts: TelegramTexts,
): String {
    val body =
        when (answer.type) {
            AnswerType.NONE_CORRECT -> {
                texts.noneCorrect
            }

            AnswerType.CANNOT_DETERMINE -> {
                texts.cannotDetermine
            }

            AnswerType.SINGLE, AnswerType.MULTIPLE -> {
                answer.answer.joinToString("; ") { label ->
                    val text =
                        answer.answerText?.takeIf { answer.answer.size == 1 && !it.equals(label, ignoreCase = true) }
                            ?: alternativeText(ocrText, label)
                    // A short answer ("Brasília", "Certo") is the whole answer; only labels get a text.
                    if (text != null && label.length <= 2) "$label) $text" else label
                }
            }
        }.ifBlank { texts.cannotDetermine }
    val number = answer.questionNumber ?: questionNumber
    val message = if (number != null) texts.numbered(number, body) else texts.unnumbered(body)
    val reviewed = if (answer.needsReview) texts.needsReview(message) else message
    val tip = answer.captureTip?.takeIf { answer.capture != null && answer.capture != CaptureQuality.OK }
    return if (tip != null) texts.withTip(reviewed, tip) else reviewed
}
