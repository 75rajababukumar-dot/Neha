package com.rajababu.neha

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * Registers Neha as a "digital assistant" so long-pressing Home (or the assist gesture)
 * opens her in active-listening mode. Pick her under
 * Settings > Apps > Default apps > Digital assistant app.
 */
class NehaVoiceInteractionService : VoiceInteractionService()

class NehaVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = NehaVoiceInteractionSession(this)
}

class NehaVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        // Home-button long press: show only the floating doll (no app) and start listening.
        try {
            if (android.provider.Settings.canDrawOverlays(context)) {
                NehaCore.init(context)
                if (NehaCore.begin()) {
                    hide()
                    return
                }
            }
        } catch (_: Throwable) {
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(MainActivity.EXTRA_AUTO_LISTEN, true)
        }
        try {
            startAssistantActivity(intent)
        } catch (e: Exception) {
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
            }
        }
        hide()
    }
}

/** A voice-interaction service must declare a recognition service; Neha uses her own pipeline, so this is a stub. */
class NehaRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        try {
            listener?.error(SpeechRecognizer.ERROR_CLIENT)
        } catch (_: Exception) {
        }
    }

    override fun onCancel(listener: Callback?) {}

    override fun onStopListening(listener: Callback?) {}
}
