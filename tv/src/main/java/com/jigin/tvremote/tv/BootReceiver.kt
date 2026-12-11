package com.jigin.tvremote.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts the receiver automatically when the TV boots. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            context.startForegroundService(Intent(context, ReceiverService::class.java))
        }
    }
}
