package com.morealm.app.ui.source

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.morealm.app.domain.entity.BuiltinThemes
import com.morealm.app.domain.image.SourceImageData
import com.morealm.app.domain.source.VerificationCodeRequest
import com.morealm.app.domain.source.VerificationCodeSession
import com.morealm.app.presentation.theme.ThemeViewModel
import com.morealm.app.ui.theme.MoRealmTheme
import dagger.hilt.android.AndroidEntryPoint

/**
 * Private Activity for the Legado-style `java.getVerificationCode(imageUrl)` bridge.
 *
 * The Activity receives only a broker request ID.  It never submits the code to a network API;
 * after confirmation the exact trimmed text is delivered back to the waiting source script.
 */
@AndroidEntryPoint
class VerificationCodeActivity : ComponentActivity() {

    private var requestId: Long = 0L
    private var terminal = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        requestId = intent.getLongExtra(EXTRA_REQUEST_ID, 0L)
        val request = VerificationCodeSession.pendingRequest(requestId)
        if (request == null || !VerificationCodeSession.bindUiCancellation(requestId) {
                if (!isFinishing) runOnUiThread { finish() }
            }) {
            finish()
            return
        }

        setContent {
            val themeViewModel: ThemeViewModel = hiltViewModel()
            val activeTheme by themeViewModel.activeTheme.collectAsStateWithLifecycle()
            MoRealmTheme(theme = activeTheme ?: BuiltinThemes.moRealm) {
                VerificationCodeContent(
                    request = request,
                    onConfirm = ::complete,
                    onCancel = ::cancel,
                )
            }
        }
    }

    private fun complete(code: String) {
        if (terminal) return
        terminal = true
        // A false result means the script was cancelled or timed out while the user was typing.
        // Closing the UI is still correct; no code is accepted by a newer request.
        VerificationCodeSession.complete(requestId, code.trim())
        finish()
    }

    private fun cancel() {
        if (terminal) return
        terminal = true
        VerificationCodeSession.cancel(requestId)
        finish()
    }

    override fun onDestroy() {
        // Covers system back, task removal, process teardown, and any unexpected Activity close.
        // The broker turns this into CancellationException for the waiting script.
        if (!terminal) VerificationCodeSession.cancel(requestId, "verification Activity closed")
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_REQUEST_ID = "verificationCodeRequestId"

        fun intent(context: android.content.Context, requestId: Long) =
            android.content.Intent(context, VerificationCodeActivity::class.java).apply {
                putExtra(EXTRA_REQUEST_ID, requestId)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VerificationCodeContent(
    request: VerificationCodeRequest,
    onConfirm: (String) -> Unit,
    onCancel: () -> Unit,
) {
    var code by rememberSaveable { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val context = LocalContext.current
    val sourceImage = remember(request) { request.toImageModel() }
    val imageRequest = remember(sourceImage) {
        ImageRequest.Builder(context)
            .data(sourceImage)
            // Verification images commonly change at the same URL.  Never reuse a stale code.
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .networkCachePolicy(CachePolicy.DISABLED)
            .addHeader("Cache-Control", "no-cache, no-store")
            .addHeader("Pragma", "no-cache")
            .crossfade(false)
            .build()
    }
    val submit = {
        val value = code.trim()
        if (value.isNotEmpty()) {
            keyboard?.hide()
            onConfirm(value)
        }
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }
    BackHandler(onBack = onCancel)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(request.title.ifBlank { "输入验证码" }) },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "取消")
                    }
                },
                actions = {
                    TextButton(onClick = submit, enabled = code.isNotBlank()) {
                        Icon(Icons.Default.Check, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("完成")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "请查看图片并输入验证码",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(16.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 280.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                AsyncImage(
                    model = imageRequest,
                    contentDescription = "验证码图片",
                    modifier = Modifier.fillMaxWidth(),
                    contentScale = ContentScale.Fit,
                )
            }
            Spacer(Modifier.height(20.dp))
            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
                label = { Text("验证码") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
            Spacer(Modifier.height(20.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                OutlinedButton(onClick = onCancel) {
                    Text("取消")
                }
                Spacer(Modifier.width(12.dp))
                Button(onClick = submit, enabled = code.isNotBlank()) {
                    Text("确认")
                }
            }
        }
    }
}

private fun VerificationCodeRequest.toImageModel(): Any {
    val source = source ?: return imageUrl
    if (!imageUrl.startsWith("http://", ignoreCase = true) &&
        !imageUrl.startsWith("https://", ignoreCase = true)
    ) {
        // Coil can still handle data/content/file models directly.  SourceImageData intentionally
        // accepts HTTP(S) only because AnalyzeUrl needs an actual request URL.
        return imageUrl
    }
    return runCatching {
        SourceImageData(
            src = imageUrl,
            sourceIdentity = source.bookSourceUrl,
            source = source,
            applyDecodeRules = false,
        )
    }.getOrDefault(imageUrl)
}
