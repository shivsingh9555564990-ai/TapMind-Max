package ai.skydive.agent.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import ai.skydive.agent.VoiceLaunch
import ai.skydive.agent.education.LessonPresenter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Isolated host-bridge allowing DeepX overlays, notifications, Quick Settings tile,
 * and visual lesson notifications to route straight into TapMind's isolated DeepX tab
 * without altering TapMind's existing launcher or navigation graph.
 */
object DeepXHostBridge {
    const val EXTRA_OPEN_DEEPX_TAB = "ai.skydive.agent.extra.OPEN_DEEPX_TAB"
    private const val HOST_MAIN_ACTIVITY_CLASS = "com.example.MainActivity"

    private val _openDeepXTabSignal = MutableStateFlow(0)
    val openDeepXTabSignal = _openDeepXTabSignal.asStateFlow()

    private val _autoListenSignal = MutableStateFlow(0)
    val autoListenSignal = _autoListenSignal.asStateFlow()

    private val _incomingSharedText = MutableStateFlow<String?>(null)
    val incomingSharedText = _incomingSharedText.asStateFlow()

    private val _incomingSharedImage = MutableStateFlow<Uri?>(null)
    val incomingSharedImage = _incomingSharedImage.asStateFlow()

    fun createLaunchDeepXIntent(
        context: Context,
        authorizeVoice: Boolean = false,
        action: String? = null
    ): Intent {
        val intent = runCatching {
            Intent(context.applicationContext, Class.forName(HOST_MAIN_ACTIVITY_CLASS))
        }.getOrElse {
            context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent()
        }
        return intent.apply {
            if (action != null) this.action = action
            putExtra(EXTRA_OPEN_DEEPX_TAB, true)
            if (authorizeVoice) {
                VoiceLaunch.authorize(this)
            }
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
    }

    fun onHostIntent(intent: Intent?, isFreshCreate: Boolean = true) {
        if (intent == null) return
        val voiceRequested = VoiceLaunch.consume(intent)
        val openDeepX = intent.getBooleanExtra(EXTRA_OPEN_DEEPX_TAB, false) ||
            intent.action == LessonPresenter.ACTION_SHOW ||
            voiceRequested
        if (openDeepX) {
            _openDeepXTabSignal.value = _openDeepXTabSignal.value + 1
        }
        if (voiceRequested) {
            _autoListenSignal.value = _autoListenSignal.value + 1
        }
        if (isFreshCreate && intent.action == Intent.ACTION_SEND && openDeepX) {
            handleIncomingShare(intent)
        }
    }

    private fun handleIncomingShare(intent: Intent) {
        val type = intent.type.orEmpty()
        if (type.startsWith("text/")) {
            val sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            if (sharedText.isNotEmpty()) {
                _incomingSharedImage.value = null
                _incomingSharedText.value = sharedText.take(16_000).dropLastWhile { it.isHighSurrogate() }
            }
        } else if (type.startsWith("image/")) {
            val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            }
            if (uri?.scheme == "content" && intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
                _incomingSharedText.value = null
                _incomingSharedImage.value = uri
            }
        }
    }

    fun clearIncomingShare() {
        _incomingSharedText.value = null
        _incomingSharedImage.value = null
    }
}
