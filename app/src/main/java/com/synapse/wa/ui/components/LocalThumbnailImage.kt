package com.synapse.wa.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.synapse.wa.data.db.MediaType
import com.synapse.wa.ui.theme.LocalReducedMotion
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import com.synapse.wa.ui.theme.SynapseMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Lazily loads a local image file thumbnail on [Dispatchers.IO] with bounded [ThumbnailBitmapCache].
 * Uses fixed square bounds + [aspectRatio] to guarantee zero layout shift during scrolling.
 */
@Composable
fun LocalThumbnailImage(
    filePath: String,
    mediaType: MediaType,
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
) {
    val reducedMotion = LocalReducedMotion.current
    val targetPx = with(LocalDensity.current) { size.roundToPx().coerceAtLeast(64) }
    val canDecodeImage = mediaType == MediaType.IMAGE || mediaType == MediaType.GIF
    val cacheKey = remember(filePath, targetPx) { "$filePath#$targetPx" }

    var bitmap by remember(cacheKey) {
        mutableStateOf(if (canDecodeImage) ThumbnailBitmapCache.get(cacheKey) else null)
    }

    LaunchedEffect(cacheKey, canDecodeImage) {
        if (!canDecodeImage || bitmap != null) return@LaunchedEffect
        val loaded =
            withContext(Dispatchers.IO) {
                decodeSampledLocalBitmap(filePath, targetPx)
            }
        if (loaded != null) {
            ThumbnailBitmapCache.put(cacheKey, loaded)
            bitmap = loaded
        }
    }

    val shape = RoundedCornerShape(SynapseCornerRadius.TacticalSmall)
    val badgeText =
        when (mediaType) {
            MediaType.IMAGE -> "IMG"
            MediaType.VIDEO -> "VID"
            MediaType.DOCUMENT -> "DOC"
            MediaType.AUDIO -> "AUD"
            MediaType.VOICE_NOTE -> "VOX"
            MediaType.GIF -> "GIF"
        }

    Box(
        modifier =
            modifier
                .size(size)
                .aspectRatio(1f)
                .clip(shape)
                .background(SynapseColors.Obsidian)
                .border(1.dp, SynapseColors.GraphiteBorder, shape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = badgeText,
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.SilverLabel,
        )

        AnimatedVisibility(
            visible = bitmap != null,
            enter = fadeIn(SynapseMotion.adaptiveTween(reducedMotion, durationMillis = 180)),
            exit = fadeOut(SynapseMotion.adaptiveTween(reducedMotion, durationMillis = 120)),
        ) {
            bitmap?.let { loaded ->
                Image(
                    bitmap = loaded.asImageBitmap(),
                    contentDescription = "$badgeText thumbnail",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

private fun decodeSampledLocalBitmap(
    path: String,
    reqSizePx: Int,
): Bitmap? {
    val file = File(path)
    if (!file.exists() || !file.isFile || !file.canRead()) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

        var inSampleSize = 1
        while (bounds.outWidth / inSampleSize > reqSizePx * 2 &&
            bounds.outHeight / inSampleSize > reqSizePx * 2
        ) {
            inSampleSize *= 2
        }

        val decodeOptions =
            BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
        BitmapFactory.decodeFile(file.absolutePath, decodeOptions)
    }.getOrNull()
}
