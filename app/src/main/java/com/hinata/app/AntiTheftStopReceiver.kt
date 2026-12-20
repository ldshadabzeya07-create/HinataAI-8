package com.hinata.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Stops the active Find-My-Phone ring siren from notification Stop action.
 */
class AntiTheftStopReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_STOP_RING = "com.hinata.app.ACTION_ANTITHEFT_STOP_RING"
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        if (intent?.action == ACTION_STOP_RING) {
            HinataAntiTheftGuardian.stopRingAlert(appCtx)
        }
    }
}
