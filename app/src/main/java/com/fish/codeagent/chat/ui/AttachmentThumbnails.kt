package com.fish.codeagent.chat.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fish.codeagent.chat.ImageAttachmentHelper
import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private sealed interface ThumbnailLoadState {
    data object Loading : ThumbnailLoadState
    data class Loaded(val bitmap: ImageBitmap) : ThumbnailLoadState
    data object Missing : ThumbnailLoadState
}

private val thumbnailCache = object : LruCache<String, ImageBitmap>(24) {}

@Composable
private fun rememberDecodedImage(path: String, maxEdge: Int): State<ThumbnailLoadState> =
    produceState<ThumbnailLoadState>(initialValue = ThumbnailLoadState.Loading, path, maxEdge) {
        val decoded = withContext(Dispatchers.IO) { decodeScaledBitmap(path, maxEdge) }
        value = if (decoded != null) ThumbnailLoadState.Loaded(decoded) else ThumbnailLoadState.Missing
    }

@Composable
fun PendingAttachmentStrip(paths: List<String>, onRemove: (String) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        paths.forEach { path ->
            Box(modifier = Modifier.size(58.dp)) {
                LocalImageThumbnail(path = path, size = 54.dp, modifier = Modifier.align(Alignment.BottomStart))
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.inverseSurface)
                        .clickable { onRemove(path) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "移除图片",
                        tint = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun LocalImageThumbnail(path: String, size: Dp, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val loadState by rememberDecodedImage(path, maxEdge = 256)
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.size(size).let { if (onClick != null) it.clickable(onClick = onClick) else it },
    ) {
        when (val st = loadState) {
            is ThumbnailLoadState.Loaded -> Image(
                bitmap = st.bitmap,
                contentDescription = "图片附件",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            ThumbnailLoadState.Loading -> Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 1.8.dp)
            }
            ThumbnailLoadState.Missing -> Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                Icon(
                    imageVector = Icons.Default.BrokenImage,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
fun ImagePreviewDialog(path: String, onDismiss: () -> Unit) {
    val loadState by rememberDecodedImage(path, maxEdge = 1280)
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            when (val st = loadState) {
                is ThumbnailLoadState.Loaded -> Image(
                    bitmap = st.bitmap,
                    contentDescription = "预览图片",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).clip(RoundedCornerShape(10.dp)),
                )
                ThumbnailLoadState.Loading -> Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                }
                ThumbnailLoadState.Missing -> Text(
                    text = "图片文件不存在或无法加载",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

private fun decodeScaledBitmap(path: String, maxEdge: Int): ImageBitmap? {
    if (!ImageAttachmentHelper.isPathAllowed(path)) return null
    val cacheKey = "$maxEdge:$path"
    thumbnailCache.get(cacheKey)?.let { return it }
    if (!File(path).isFile) return null
    return SafeFileIo.safeRunCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (longest / sample > maxEdge) sample *= 2
        val img = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
        if (img != null && maxEdge <= 256) thumbnailCache.put(cacheKey, img)
        img
    }.getOrNull()
}
