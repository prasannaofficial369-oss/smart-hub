package com.example.universalsensorbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action == "android.intent.action.BOOT_COMPLETED") {
            Log.i("BootCompletedReceiver", "Boot completed, starting bridge service")
            context?.let { ctx ->
                val startIntent = Intent(ctx, SensorBridgeService::class.java).apply {
                    action = SensorBridgeService.ACTION_START
                }
                ctx.startForegroundService(startIntent)
            }
        }
    }
}