package com.dkraft.powhvm6

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the alert monitor after a reboot or an app update, if the user turned it on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val a = intent.action
        if (a == Intent.ACTION_BOOT_COMPLETED || a == Intent.ACTION_MY_PACKAGE_REPLACED) {
            AlertMonitorService.sync(context.applicationContext)
        }
    }
}
