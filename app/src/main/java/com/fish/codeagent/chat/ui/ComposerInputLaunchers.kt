package com.fish.codeagent.chat.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.util.Locale

internal data class ComposerMediaActions(
    val openImagePicker: () -> Unit,
    val startDictation: () -> Unit,
)

@Composable
internal fun rememberComposerMediaActions(
    maxImages: Int = 3,
    onImagesPicked: (List<Uri>) -> Unit,
    onDictationText: (String) -> Unit,
): ComposerMediaActions {
    val ctx = LocalContext.current

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxImages),
    ) { selectedUris ->
        if (selectedUris.isNotEmpty()) {
            onImagesPicked(selectedUris)
        }
    }

    val dictationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { activityResult ->
        if (activityResult.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val candidates = activityResult.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        val recognized = candidates?.firstOrNull()?.trim().orEmpty()
        if (recognized.isNotEmpty()) {
            onDictationText(recognized)
        }
    }

    return remember(ctx, galleryLauncher, dictationLauncher) {
        ComposerMediaActions(
            openImagePicker = {
                try {
                    galleryLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(ctx, "当前设备未安装系统图片选择器", Toast.LENGTH_SHORT).show()
                }
            },
            startDictation = {
                val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                speechIntent.putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                )
                speechIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                speechIntent.putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出你的需求或编码指令")
                try {
                    dictationLauncher.launch(speechIntent)
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(ctx, "当前设备未安装系统语音识别服务", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}
