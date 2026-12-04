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

import android.graphics.Bitmap
import androidx.core.graphics.scale
import com.questvision.camera.CaptureRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt

/** Longest edge of the photo shown on Telegram: enough to see the framing, small to upload. */
private const val PREVIEW_MAX_DIMENSION = 1_280
private const val PREVIEW_JPEG_QUALITY = 75

/** The photo as the camera took it, for the user at the computer to see what went wrong. */
fun interface CapturePhotos {
    /** A small upright JPEG of [file]; null when it can't be read. */
    suspend fun preview(file: File): ByteArray?

    companion object {
        val None = CapturePhotos { null }
    }
}

@Singleton
class JpegCapturePhotos
    @Inject
    constructor(
        private val captures: CaptureRepository,
    ) : CapturePhotos {
        override suspend fun preview(file: File): ByteArray? {
            val photo = captures.loadForReview(file) ?: return null
            return withContext(Dispatchers.Default) {
                val scale = PREVIEW_MAX_DIMENSION.toFloat() / max(photo.width, photo.height)
                val small =
                    if (scale < 1f) {
                        photo.scale(
                            (photo.width * scale).roundToInt().coerceAtLeast(1),
                            (photo.height * scale).roundToInt().coerceAtLeast(1),
                        )
                    } else {
                        photo
                    }
                val bytes =
                    ByteArrayOutputStream().use { out ->
                        small.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, out)
                        out.toByteArray()
                    }
                if (small !== photo) small.recycle()
                photo.recycle()
                bytes
            }
        }
    }
