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
package com.questvision.camera

import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.questvision.camera.ai.AssessmentIssue
import com.questvision.camera.ai.AutoAnalysisCoordinator
import com.questvision.camera.ai.FramingHint
import com.questvision.camera.ai.QuestionAssessment
import com.questvision.camera.ai.assessQuestion
import com.questvision.camera.ai.framingHint
import com.questvision.camera.ai.questionOrder
import com.questvision.camera.data.AiStatus
import com.questvision.camera.data.DeleteResult
import com.questvision.camera.data.QuestionEntity
import com.questvision.camera.data.QuestionRepository
import com.questvision.camera.data.plainText
import com.questvision.camera.detection.CaptureTicket
import com.questvision.camera.detection.FrameMetrics
import com.questvision.camera.detection.LumaFrame
import com.questvision.camera.detection.MonitoringSession
import com.questvision.camera.detection.MonitoringState
import com.questvision.camera.detection.MonitoringStats
import com.questvision.camera.detection.TextDecision
import com.questvision.camera.recognition.RecognizedText
import com.questvision.camera.recognition.TextFingerprint
import com.questvision.camera.recognition.TextRecognitionEngine
import com.questvision.camera.recognition.TextVerdict
import com.questvision.camera.telegram.FramingHints
import com.questvision.camera.telegram.SendingPause
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Locale
import javax.inject.Inject

private const val DETECTION_TAG = "QuestVisionDetect"
private const val OCR_TAG = "QuestVisionOcr"

/** How often the free storage is checked while monitoring. */
private const val ROOM_CHECK_INTERVAL_MS = 5_000L

/** `PowerManager.THERMAL_STATUS_SEVERE`: the system is already throttling hard. */
private const val THERMAL_STATUS_SEVERE = 3

/** Unplugged at this charge or less, monitoring pauses. */
private const val LOW_BATTERY_PERCENT = 15

/** The reason told to the user when a question isn't sent, most actionable first. */
private val NOT_SENT_PRIORITY =
    listOf(
        AssessmentIssue.POSSIBLY_CUT,
        AssessmentIssue.NO_ALTERNATIVES,
        AssessmentIssue.ALTERNATIVES_OUT_OF_SEQUENCE,
        AssessmentIssue.LOW_CONFIDENCE,
        AssessmentIssue.NO_STATEMENT,
        AssessmentIssue.NO_QUESTION_START,
    )

/** Monitoring this long without the image holding still sends a framing tip. */
private const val UNSETTLED_TIP_MS = 15_000L

/**
 * While monitoring, a photo this often, each one sent to the AI as is: it reads every photo, answers,
 * and says when the question is cut or confusing (tip and photo on Telegram) or when there is none.
 * The next photo waits for the previous answer, so a slow reply never builds a backlog.
 */
internal const val PHOTO_INTERVAL_MS = 10_000L

/** A recognition taking longer than this counts as failed. */
private const val OCR_TIMEOUT_MS = 15_000L

@HiltViewModel
class QuestVisionCameraViewModel
    @Inject
    constructor(
        private val captureRepository: CaptureRepository,
        private val textRecognition: TextRecognitionEngine,
        private val questionRepository: QuestionRepository,
        private val autoAnalysis: AutoAnalysisCoordinator,
        /** Framing tips for the user at the computer (Telegram, when switched on). */
        private val framing: FramingHints = FramingHints.None,
    ) : ViewModel(),
        CameraSessionListener {
        private val _uiState =
            MutableStateFlow<QuestVisionCameraUiState>(QuestVisionCameraUiState.Initial)
        val uiState: StateFlow<QuestVisionCameraUiState> = _uiState.asStateFlow()

        // The file shown in review; automatic captures may land while it is open.
        private var reviewFile: File? = null
        private var reviewJob: Job? = null

        // The visual detector proposes candidates; the photo's text decides (verifyText).
        private val monitoringSession =
            MonitoringSession(verifyText = true, onMetrics = { metrics ->
                lastMetrics = metrics
                logMetrics(metrics)
            })

        // Text recognition of the photo being verified; one at a time, like the session's candidate.
        private var verificationJob: Job? = null

        // Metrics of the most recent sample, i.e. of the decision when a capture is requested.
        private var lastMetrics: FrameMetrics? = null

        // When the in-flight automatic capture was requested, to log the decision → photo latency.
        private var autoCaptureRequestedAtNanos = 0L

        // Free-space check, at most every few seconds (a filesystem call per frame is wasteful).
        private var roomCheckedAtMs = Long.MIN_VALUE
        private var hasRoom = true

        private fun hasRoomForCaptures(nowMs: Long): Boolean {
            if (roomCheckedAtMs == Long.MIN_VALUE || nowMs - roomCheckedAtMs >= ROOM_CHECK_INTERVAL_MS || nowMs < roomCheckedAtMs) {
                roomCheckedAtMs = nowMs
                hasRoom = captureRepository.hasRoomForCaptures()
            }
            return hasRoom
        }

        // Label of the current monitoring session, recorded in automatic captures' file names.
        private var sessionLabel: String? = null

        // The automatic capture in flight, if any. Kept after the session stops so its late result
        // is still recognized as automatic (no review pops up) and ignored by the session.
        private var autoCapture: Pair<CaptureTicket, File>? = null

        /**
         * How often monitoring takes a photo for the AI ([PHOTO_INTERVAL_MS]). Null brings back the
         * older trigger, a detected change of the screen, which only its tests still use.
         */
        internal var photoIntervalMs: Long? = PHOTO_INTERVAL_MS

        // The periodic photo in flight (sequence, file), when the last one was taken (frame clock), and
        // the session's count. Like [autoCapture], a late result after the session stopped is deleted.
        private var periodicPhoto: Pair<Int, File>? = null
        private var lastPhotoAtMs: Long? = null
        private var photoSequence = 0

        init {
            // Requests run in this scope: leaving the screen cancels one in flight (recorded as such).
            // A limit or an error stops only the sending: the camera keeps capturing (capture-only).
            autoAnalysis.attach(viewModelScope)
            viewModelScope.launch {
                autoAnalysis.state.collect { auto -> updatePreviewing { it.copy(autoAnalysis = auto) } }
            }
            viewModelScope.launch {
                // Repair what an interruption may have left between files and database (and import
                // captures from before the database), then apply retention.
                val report = questionRepository.reconcile()
                Log.i(DETECTION_TAG, "database reconciled: $report")
                questionRepository.prune()
                questionRepository.pruneStalePending()
                _uiState.value = previewingState()
            }
        }

        fun setZoom(ratio: Float) {
            updatePreviewing { it.copy(zoomRatio = ratio.coerceIn(it.minZoom, it.maxZoom)) }
        }

        /** Requests a manual capture; the screen hands the resulting `pendingCapture` to the controller. */
        fun capture() {
            val state = _uiState.value as? QuestVisionCameraUiState.Previewing ?: return
            // canCapture is false while a capture is pending, so a double tap can't queue a second one.
            if (!state.canCapture) return
            _uiState.value =
                state.copy(
                    pendingCapture = captureRepository.newManualCaptureFile(),
                    notice = null,
                )
        }

        /**
         * Starts monitoring. When the session could make real automatic requests, it first shows the
         * terms and waits for [confirmRealSession]; nothing starts on its own.
         */
        fun startMonitoring() {
            val state = _uiState.value as? QuestVisionCameraUiState.Previewing ?: return
            val startsNewSession = monitoringSession.state == MonitoringState.IDLE || monitoringSession.state == MonitoringState.ERROR
            if (startsNewSession && autoAnalysis.needsConsentToStart && state.realSessionTerms == null) {
                viewModelScope.launch {
                    val terms = autoAnalysis.sessionTerms()
                    updatePreviewing { it.copy(realSessionTerms = terms) }
                }
                return
            }
            beginMonitoring(consented = false)
        }

        /** The user accepted the terms of a session with real automatic requests. */
        fun confirmRealSession() {
            if ((_uiState.value as? QuestVisionCameraUiState.Previewing)?.realSessionTerms == null) return
            updatePreviewing { it.copy(realSessionTerms = null) }
            beginMonitoring(consented = true)
        }

        /** The user declined: no session starts. */
        fun declineRealSession() {
            updatePreviewing { it.copy(realSessionTerms = null) }
        }

        private fun beginMonitoring(consented: Boolean) =
            updateMonitoring {
                val startsNewSession =
                    monitoringSession.state == MonitoringState.IDLE ||
                        monitoringSession.state == MonitoringState.ERROR
                monitoringSession.start()
                if (startsNewSession) {
                    val startedAt = System.currentTimeMillis()
                    val label = formatSessionLabel(startedAt)
                    sessionLabel = label
                    lastPhotoAtMs = null
                    photoSequence = 0
                    viewModelScope.launch { questionRepository.startSession(label, startedAt) }
                    // Only this session's questions may be analyzed, within the limits; real requests
                    // also need the consent given for this very session.
                    autoAnalysis.startSession(label, consented)
                }
            }

        /**
         * Pauses monitoring (and sending) when the phone overheats or runs low on battery unplugged,
         * and tells the user on Telegram: they are at the computer, not looking at the phone. It
         * resumes only by the user's hand.
         */
        fun onDeviceCondition(condition: DeviceCondition) {
            if (!monitoringSession.state.isAnalyzing) return
            val battery = condition.batteryPercent
            val reason =
                when {
                    condition.thermalStatus >= THERMAL_STATUS_SEVERE -> SendingPause.DEVICE_HOT
                    battery != null && battery <= LOW_BATTERY_PERCENT && !condition.charging -> SendingPause.BATTERY_LOW
                    else -> return
                }
            pauseMonitoring()
            notify(if (reason == SendingPause.DEVICE_HOT) Notice.DEVICE_HOT else Notice.BATTERY_LOW)
            framing.reportPaused(reason)
        }

        fun pauseMonitoring() =
            updateMonitoring {
                monitoringSession.pause()
                autoAnalysis.pause()
            }

        fun resumeMonitoring() =
            updateMonitoring {
                monitoringSession.resume()
                autoAnalysis.resume()
            }

        fun stopMonitoring() =
            updateMonitoring {
                monitoringSession.stop()
                // Queued questions stay PENDING for manual use; a request in flight completes.
                autoAnalysis.endSession()
                // An unverified photo is never kept as a valid capture.
                verificationJob?.cancel()
                sessionLabel?.let { label ->
                    viewModelScope.launch { questionRepository.endSession(label, System.currentTimeMillis()) }
                }
            }

        /**
         * Opens the capture history over the viewfinder. The camera and any monitoring session keep
         * running underneath, so automatic captures continue (and appear in the list) meanwhile.
         */
        fun openHistory() {
            updatePreviewing { it.copy(history = it.history ?: emptyList()) }
            refreshHistory()
        }

        fun closeHistory() {
            updatePreviewing { it.copy(history = null) }
        }

        /** Opens a stored capture full size. */
        fun openCapture(file: File) = openReview(file)

        /** A small upright thumbnail for the history grid (cached by the repository). */
        suspend fun loadThumbnail(file: File): Bitmap? = captureRepository.loadThumbnail(file)

        fun closeReview() {
            reviewJob?.cancel()
            reviewFile = null
            updatePreviewing { it.copy(review = null, reviewFile = null, reviewPhotoMissing = false) }
        }

        /** Preserves the capture under review (exempt from retention) and closes the review. */
        fun keepReviewedCapture() {
            val file = reviewFile
            closeReview()
            if (file == null) return
            viewModelScope.launch {
                questionRepository.preserve(file)
                refreshHistory()
            }
        }

        /** Deletes the capture under review and closes the review. */
        fun discardReviewedCapture() {
            val file = reviewFile
            closeReview()
            if (file == null) return
            viewModelScope.launch {
                when (questionRepository.delete(file)) {
                    DeleteResult.DELETED -> Unit
                    DeleteResult.IN_ANALYSIS -> notify(Notice.DISCARD_REFUSED)
                    DeleteResult.FAILED -> notify(Notice.DISCARD_FAILED)
                }
                refreshHistory()
            }
        }

        /** Shows what a cleanup of pending captures would remove; nothing is removed yet. */
        fun requestPendingCleanup() {
            viewModelScope.launch {
                val preview = questionRepository.pendingCleanupPreview()
                updatePreviewing { it.copy(pendingCleanup = preview) }
            }
        }

        fun cancelPendingCleanup() {
            updatePreviewing { it.copy(pendingCleanup = null) }
        }

        /** Removes the previewed pending captures that are still cleanable (see QuestionRepository.deletePending). */
        fun confirmPendingCleanup() {
            val preview = (_uiState.value as? QuestVisionCameraUiState.Previewing)?.pendingCleanup ?: return
            updatePreviewing { it.copy(pendingCleanup = null) }
            if (preview.count == 0) return
            viewModelScope.launch {
                val removed = questionRepository.deletePending(preview)
                updatePreviewing { it.copy(cleanedCount = removed, notice = Notice.PENDING_CLEANED) }
                refreshHistory()
            }
        }

        fun dismissNotice() {
            updatePreviewing { it.copy(notice = null) }
        }

        fun retry() {
            _uiState.value = previewingState()
        }

        override fun onCameraStatusChanged(status: CameraStatus) {
            // Frames stop when the camera closes (app in background, screen left): pause the session
            // so it never resumes analyzing on its own.
            if (status == CameraStatus.CLOSED) {
                monitoringSession.pause()
                autoAnalysis.pause()
            }
            updatePreviewing { it.copy(cameraStatus = status).withMonitoring() }
        }

        override fun onZoomRangeChanged(
            min: Float,
            max: Float,
        ) {
            updatePreviewing {
                it.copy(minZoom = min, maxZoom = max, zoomRatio = it.zoomRatio.coerceIn(min, max))
            }
        }

        override fun onNoBackCamera() {
            _uiState.value = QuestVisionCameraUiState.Unsupported
        }

        override fun onBindFailed() {
            _uiState.value = QuestVisionCameraUiState.Error
        }

        override fun onFrameAnalyzed(frame: LumaFrame) {
            val state = _uiState.value as? QuestVisionCameraUiState.Previewing ?: return
            if (monitoringSession.state.isAnalyzing && !hasRoomForCaptures(frame.timestampMs)) {
                monitoringSession.pause()
                autoAnalysis.pause()
                _uiState.value = state.copy(notice = Notice.STORAGE_LOW).withMonitoring()
                return
            }
            photoIntervalMs?.let { interval ->
                takePeriodicPhoto(state, frame.timestampMs, interval)
                return
            }
            val canCaptureNow = state.pendingCapture == null && state.cameraStatus == CameraStatus.ACTIVE
            val startedNanos = System.nanoTime()
            val ticket = monitoringSession.onFrame(frame, canCaptureNow)
            Log.d(DETECTION_TAG, "detector step ${(System.nanoTime() - startedNanos) / 1_000}µs")
            trackSettling(frame.timestampMs)
            if (ticket == null) {
                _uiState.value = state.withMonitoring()
                return
            }
            // No user involvement from here: the screen hands pendingCapture to the controller, which
            // writes the JPEG and reports back through onCaptureSaved / onCaptureFailed.
            val label = sessionLabel ?: formatSessionLabel(System.currentTimeMillis()).also { sessionLabel = it }
            val file = captureRepository.newAutomaticCaptureFile(label, ticket.sequence)
            autoCapture = ticket to file
            autoCaptureRequestedAtNanos = System.nanoTime()
            Log.i(DETECTION_TAG, "auto capture #${ticket.sequence} requested -> ${file.name} because ${decisionReason()}")
            _uiState.value = state.copy(pendingCapture = file).withMonitoring()
        }

        /**
         * Takes the next periodic photo when it is due ([intervalMs] after the last one, by the frames'
         * clock) and the AI is free to take it at once (see AutoAnalysisCoordinator.readyForPhoto):
         * nothing waits in line, and nothing is photographed while sending is paused or stopped.
         */
        private fun takePeriodicPhoto(
            state: QuestVisionCameraUiState.Previewing,
            nowMs: Long,
            intervalMs: Long,
        ) {
            val last = lastPhotoAtMs
            val due = last == null || nowMs - last >= intervalMs || nowMs < last
            val free = state.pendingCapture == null && state.cameraStatus == CameraStatus.ACTIVE && periodicPhoto == null
            if (!monitoringSession.state.isAnalyzing || !due || !free || !autoAnalysis.readyForPhoto) {
                _uiState.value = state.withMonitoring()
                return
            }
            lastPhotoAtMs = nowMs
            val label = sessionLabel ?: formatSessionLabel(System.currentTimeMillis()).also { sessionLabel = it }
            val sequence = ++photoSequence
            val file = captureRepository.newAutomaticCaptureFile(label, sequence)
            periodicPhoto = sequence to file
            Log.i(DETECTION_TAG, "periodic photo #$sequence requested -> ${file.name}")
            _uiState.value = state.copy(pendingCapture = file).withMonitoring()
        }

        /** A periodic photo on disk: recorded and handed to the AI as is (no local reading or check). */
        private fun onPeriodicPhotoSaved(
            sequence: Int,
            file: File,
        ) {
            viewModelScope.launch {
                val complete = captureRepository.isCompleteCapture(file)
                monitoringSession.countPeriodicPhoto(saved = complete)
                updatePreviewing {
                    it.copy(pendingCapture = null, notice = if (!complete) Notice.CAPTURE_FAILED else it.notice).withMonitoring()
                }
                // Incomplete, or the session ended meanwhile: never kept.
                if (!complete || (!monitoringSession.state.isAnalyzing && monitoringSession.state != MonitoringState.PAUSED)) {
                    captureRepository.delete(file)
                    return@launch
                }
                val row = record(file, CaptureOrigin.AUTOMATIC, sessionLabel, sequence, ocr = null, AiStatus.PENDING) ?: return@launch
                autoAnalysis.submitPhoto(row)
                onCaptureStored()
            }
        }

        // Since when the image hasn't settled during monitoring (null while still or not monitoring).
        private var unsettledSinceMs: Long? = null

        /** An image that never holds still for long (focus hunting, a shaky stand) is worth a tip. */
        private fun trackSettling(nowMs: Long) {
            val metrics = lastMetrics
            if (!monitoringSession.state.isAnalyzing || metrics == null || metrics.stableForMs > 0) {
                unsettledSinceMs = null
                return
            }
            val since = unsettledSinceMs ?: nowMs.also { unsettledSinceMs = it }
            if (nowMs - since >= UNSETTLED_TIP_MS) {
                framing.report(FramingHint.UNSTABLE)
                unsettledSinceMs = nowMs
            }
        }

        override fun onFrameAnalysisUnavailable() {
            monitoringSession.stop()
            updatePreviewing { it.copy(isMonitoringAvailable = false).withMonitoring() }
        }

        override fun onCaptureSaved(file: File) {
            periodicPhoto?.takeIf { it.second == file }?.let { (sequence, _) ->
                periodicPhoto = null
                onPeriodicPhotoSaved(sequence, file)
                return
            }
            val auto = autoCapture?.takeIf { it.second == file }
            if (auto == null) {
                // Manual capture: show it so the user can keep or discard it. Recorded without OCR and
                // never sent to the AI on its own (only on command, in a later phase).
                updatePreviewing { it.copy(pendingCapture = null) }
                openReview(file)
                val sessionId = sessionLabel.takeIf { monitoringSession.state != MonitoringState.IDLE }
                viewModelScope.launch {
                    record(file, CaptureOrigin.MANUAL, sessionId, sequence = null, ocr = null, AiStatus.NOT_REQUESTED)
                    onCaptureStored()
                }
                return
            }
            autoCapture = null
            viewModelScope.launch {
                // Count only what is really on disk: CameraX reporting success isn't enough.
                val complete = captureRepository.isCompleteCapture(file)
                val current = monitoringSession.onCaptureFinished(auto.first, success = complete)
                Log.i(
                    DETECTION_TAG,
                    "auto capture ${file.name} complete=$complete verifying=$current " +
                        "latency=${(System.nanoTime() - autoCaptureRequestedAtNanos) / 1_000_000}ms",
                )
                updatePreviewing {
                    it
                        .copy(
                            pendingCapture = null,
                            notice = if (!complete) Notice.CAPTURE_FAILED else it.notice,
                        ).withMonitoring()
                }
                when {
                    current -> verify(auto.first, file)

                    // Incomplete, or from a session that has ended: never kept as a valid capture.
                    else -> captureRepository.delete(file)
                }
            }
        }

        /**
         * Reads the text of a saved automatic photo and lets the session decide: a new question is
         * kept and counted; a duplicate or unreadable photo is deleted; a recognition error or
         * timeout deletes it too, and the same screen is retried. Runs off the main thread (decoding
         * on IO, ML Kit on its own threads); the session is VERIFYING meanwhile, so no other
         * candidate is processed.
         */
        private fun verify(
            ticket: CaptureTicket,
            file: File,
        ) {
            verificationJob =
                viewModelScope.launch {
                    val startedNanos = System.nanoTime()
                    var decided = false
                    var recognized: RecognizedText? = null
                    var assessment: QuestionAssessment? = null
                    try {
                        val text =
                            try {
                                // In question order: what is stored, compared and sent reads like the screen.
                                val raw = questionOrder(withTimeout(OCR_TIMEOUT_MS) { textRecognition.recognize(file) })
                                recognized = raw
                                assessment = assessQuestion(raw)
                                TextFingerprint.of(raw)
                            } catch (exc: TimeoutCancellationException) {
                                Log.w(OCR_TAG, "OCR timed out for ${file.name}")
                                null
                            } catch (exc: CancellationException) {
                                throw exc
                            } catch (exc: Exception) {
                                Log.w(OCR_TAG, "OCR failed for ${file.name}", exc)
                                null
                            }
                        val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000
                        val decision =
                            text?.let {
                                // The signature keeps near-identical questions ("correta" / "incorreta") apart.
                                val signed = TextFingerprint(it.lines, assessment?.signature)
                                monitoringSession.onTextRecognized(ticket, signed, complete = assessment?.sendable == true)
                            }
                        decided = true
                        when {
                            text == null -> {
                                monitoringSession.onTextRecognitionFailed(ticket)
                                captureRepository.delete(file)
                                notify(Notice.TEXT_READ_FAILED)
                            }

                            decision == null -> {
                                // The session ended meanwhile.
                                captureRepository.delete(file)
                            }

                            else -> {
                                logDecision(file, text, decision, elapsedMs)
                                applyDecision(ticket, file, decision, recognized, assessment)
                            }
                        }
                    } finally {
                        // Cancelled (session stopped) before a decision: drop the unverified photo.
                        if (!decided) withContext(NonCancellable) { captureRepository.delete(file) }
                    }
                }
        }

        /**
         * Applies a verified photo: a new photo showing a question (a title or answer lines, even if the
         * local reading is incomplete) is recorded and handed to the automatic analysis, which sends the
         * photo to the AI, unless the AI already saw it (then the fresh photo is dropped, like a
         * duplicate of this session); one without any question is recorded for manual use and not
         * sent; duplicates and unreadable photos are deleted.
         */
        private suspend fun applyDecision(
            ticket: CaptureTicket,
            file: File,
            decision: TextDecision,
            recognized: RecognizedText?,
            assessment: QuestionAssessment?,
        ) {
            if (decision.keep) {
                if (decision.verdict == TextVerdict.NEW_QUESTION && recognized != null) {
                    val earlier = autoAnalysis.findSentToAi(plainText(recognized))
                    if (earlier != null) {
                        captureRepository.delete(file)
                        autoAnalysis.reportAlreadyAnalyzed(earlier.questionNumber ?: assessment?.questionNumber)
                        notify(Notice.ALREADY_ANALYZED)
                        return
                    }
                }
                val row = record(file, CaptureOrigin.AUTOMATIC, sessionLabel, ticket.sequence, recognized, AiStatus.PENDING)
                if (row != null && assessment != null) {
                    if (assessment.sendable) {
                        // The AI reads the photo and judges it; a local tip would only repeat (or contradict) it.
                        if (assessment.usable) framing.report(null)
                        notify(Notice.AUTO_CAPTURE_SAVED)
                        autoAnalysis.submit(row, assessment)
                    } else {
                        val hint = recognized?.let { framingHint(it, assessment) }
                        val number = assessment.questionNumber
                        val issue = NOT_SENT_PRIORITY.firstOrNull { it in assessment.issues }
                        if (number != null && issue != null) framing.reportNotSent(number, issue, hint) else hint?.let(framing::report)
                        notify(Notice.INCOMPLETE_SAVED)
                        autoAnalysis.reportIncomplete(assessment)
                    }
                }
                onCaptureStored()
            } else {
                captureRepository.delete(file)
                if (decision.verdict == TextVerdict.UNREADABLE) framing.report(FramingHint.NO_QUESTION)
                notify(
                    if (decision.verdict == TextVerdict.UNREADABLE) {
                        Notice.UNREADABLE_IGNORED
                    } else {
                        Notice.DUPLICATE_IGNORED
                    },
                )
            }
        }

        private fun notify(notice: Notice) {
            updatePreviewing { it.copy(notice = notice).withMonitoring() }
        }

        private fun logDecision(
            file: File,
            text: TextFingerprint,
            decision: TextDecision,
            elapsedMs: Long,
        ) {
            Log.i(OCR_TAG, ocrDecisionLog(file.name, text, decision, elapsedMs, monitoringSession.stats))
        }

        override fun onCaptureFailed(file: File) {
            periodicPhoto?.takeIf { it.second == file }?.let {
                periodicPhoto = null
                monitoringSession.countPeriodicPhoto(saved = false)
                Log.i(DETECTION_TAG, "periodic photo ${file.name} failed")
            }
            autoCapture?.takeIf { it.second == file }?.let { auto ->
                autoCapture = null
                monitoringSession.onCaptureFinished(auto.first, success = false)
                Log.i(DETECTION_TAG, "auto capture ${file.name} failed ${monitoringSession.stats}")
            }
            updatePreviewing {
                it.copy(pendingCapture = null, notice = Notice.CAPTURE_FAILED).withMonitoring()
            }
            viewModelScope.launch { captureRepository.delete(file) }
        }

        /**
         * Records a stored photo in the database. A failure is never silent: the user sees a notice,
         * the photo stays on disk, and the next start imports it (see QuestionRepository.reconcile).
         */
        private suspend fun record(
            file: File,
            origin: CaptureOrigin,
            sessionId: String?,
            sequence: Int?,
            ocr: RecognizedText?,
            aiStatus: AiStatus,
        ): QuestionEntity? {
            val capturedAt = parseCaptureEntry(file, isPreserved = false).capturedAtMs
            val result = questionRepository.recordCapture(file, origin, sessionId, sequence, capturedAt, ocr, aiStatus)
            result.exceptionOrNull()?.let { error ->
                // The exception type only: no OCR text or paths beyond the file name.
                Log.w(DETECTION_TAG, "could not record ${file.name}: ${error.javaClass.simpleName}")
                notify(Notice.RECORD_FAILED)
            }
            return result.getOrNull()
        }

        /** Applies retention after a new capture and refreshes an open history. */
        private fun onCaptureStored() {
            viewModelScope.launch {
                // The new capture is the newest, so retention can never remove it here.
                questionRepository.prune()
                refreshHistory()
            }
        }

        private fun refreshHistory() {
            if ((_uiState.value as? QuestVisionCameraUiState.Previewing)?.history == null) return
            viewModelScope.launch {
                val entries = questionRepository.history()
                updatePreviewing { if (it.history != null) it.copy(history = entries) else it }
            }
        }

        private fun openReview(file: File) {
            reviewJob?.cancel()
            reviewJob =
                viewModelScope.launch {
                    val bitmap = captureRepository.loadForReview(file)
                    if (bitmap != null) {
                        reviewFile = file
                        updatePreviewing { it.copy(review = bitmap, reviewFile = file, reviewPhotoMissing = false) }
                    } else if (questionRepository.question(file)?.let {
                            it.aiStatus != AiStatus.NOT_REQUESTED &&
                                it.aiStatus != AiStatus.PENDING
                        } ==
                        true
                    ) {
                        // The photo is gone but the AI saw it: its answer is still there to read.
                        reviewFile = file
                        updatePreviewing { it.copy(review = null, reviewFile = file, reviewPhotoMissing = true) }
                    } else {
                        // The file vanished (e.g. pruned) or is unreadable: show what remains.
                        refreshHistory()
                    }
                }
        }

        private fun previewingState(): QuestVisionCameraUiState.Previewing = QuestVisionCameraUiState.Previewing().withMonitoring()

        private fun QuestVisionCameraUiState.Previewing.withMonitoring(): QuestVisionCameraUiState.Previewing =
            copy(
                monitoring = monitoringSession.state,
                autoCaptureCount = monitoringSession.autoCaptureCount,
                monitoringStats = monitoringSession.stats,
                session = sessionLabel,
                autoAnalysis = this@QuestVisionCameraViewModel.autoAnalysis.state.value,
            )

        private inline fun updateMonitoring(action: () -> Unit) {
            action()
            updatePreviewing { it.withMonitoring() }
        }

        private inline fun updatePreviewing(
            crossinline transform: (QuestVisionCameraUiState.Previewing) -> QuestVisionCameraUiState.Previewing,
        ) {
            _uiState.update { current ->
                if (current is QuestVisionCameraUiState.Previewing) transform(current) else current
            }
        }

        /** Why the detector asked for the capture, from the deciding sample's metrics. */
        private fun decisionReason(): String {
            val m = lastMetrics ?: return "unknown"
            return String.format(
                Locale.US,
                "change=%.4f>%.4f stable=%dms motion=%.4f drift=%.4f<=%.4f outliers=%d nearestCapture=%.4f>%.4f",
                m.change,
                m.changeThreshold,
                m.stableForMs,
                m.motion,
                m.drift,
                m.stillThreshold,
                m.outliers,
                m.nearestCapture,
                m.duplicateThreshold,
            )
        }

        // motion/median/drift/floor/thr: structure metric (decisions). fine: pre-fix metric (diagnosis).
        // luma/sharp: exposure and focus, to tell lighting or autofocus apart from real movement.
        private fun logMetrics(metrics: FrameMetrics) {
            Log.d(
                DETECTION_TAG,
                String.format(
                    Locale.US,
                    "t=%d motion=%.4f median=%.4f fine=%.4f drift=%.4f floor=%.4f thr=%.4f " +
                        "change=%.4f changeThr=%.4f dupThr=%.4f nearest=%.4f stable=%dms outliers=%d " +
                        "luma=%.1f sharp=%.1f phase=%s outcome=%s hold=%s",
                    metrics.timestampMs,
                    metrics.motion,
                    metrics.medianMotion,
                    metrics.fineMotion,
                    metrics.drift,
                    metrics.noiseFloor,
                    metrics.stillThreshold,
                    metrics.change,
                    metrics.changeThreshold,
                    metrics.duplicateThreshold,
                    metrics.nearestCapture,
                    metrics.stableForMs,
                    metrics.outliers,
                    metrics.meanLuma,
                    metrics.sharpness,
                    metrics.phase,
                    metrics.outcome,
                    metrics.hold,
                ),
            )
        }
    }

/**
 * The OCR diagnostic line: verdict, timing, word and line counts, match metrics and the session
 * counters. Never any recognized text, not even a few words, so the questions stay out of Logcat. The
 * 64-bit simhash identifies the word set for telling duplicates apart without revealing it.
 */
internal fun ocrDecisionLog(
    fileName: String,
    text: TextFingerprint,
    decision: TextDecision,
    elapsedMs: Long,
    stats: MonitoringStats,
): String {
    val c = decision.comparison
    return String.format(
        Locale.US,
        "%s %s ocr=%dms tokens=%d lines=%d words=%d novel=%d ratio=%.3f run=%d closest=%d simhash=%016x %s",
        fileName,
        decision.verdict,
        elapsedMs,
        text.tokens.size,
        text.lines.size,
        c.confidentTokens,
        c.novelTokens,
        c.novelRatio,
        c.longestNovelRun,
        c.closestIndex,
        text.simHash,
        stats,
    )
}
