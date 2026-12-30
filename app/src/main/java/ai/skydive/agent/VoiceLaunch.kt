package ai.skydive.agent

import ai.skydive.agent.agent.*
import ai.skydive.agent.brain.*
import ai.skydive.agent.capabilities.*
import ai.skydive.agent.core.*
import ai.skydive.agent.holo.*
import ai.skydive.agent.mcp.*
import ai.skydive.agent.overlay.*
import ai.skydive.agent.permissions.*
import ai.skydive.agent.screen.*
import ai.skydive.agent.service.*
import ai.skydive.agent.ui.*
import ai.skydive.agent.vision.*
import ai.skydive.agent.voice.*


import android.content.Intent
import android.os.SystemClock
import java.util.UUID

/** A tile or HUD tap grants one short-lived launch. An arbitrary exported intent never grants mic access. */
internal object VoiceLaunch {
    private const val EXTRA = "ai.skydive.agent.extra.VOICE_REQUEST"
    private var pending: String? = null
    private var issuedAt = 0L

    @Synchronized
    fun authorize(intent: Intent) {
        val nonce = UUID.randomUUID().toString()
        pending = nonce
        issuedAt = SystemClock.elapsedRealtime()
        intent.putExtra(EXTRA, nonce)
    }

    @Synchronized
    fun consume(intent: Intent?): Boolean {
        val supplied = intent?.getStringExtra(EXTRA) ?: return false
        intent.removeExtra(EXTRA)
        if (pending != supplied) return false
        pending = null
        return SystemClock.elapsedRealtime() - issuedAt in 0L..30_000L
    }
}
