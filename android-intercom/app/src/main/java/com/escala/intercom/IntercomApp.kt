package com.escala.intercom

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.escala.intercom.data.IntercomSettings

class IntercomApp : Application() {

    override fun onCreate() {
        super.onCreate()
        IntercomSettings.init(this)
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "intercom_service"
    }
}
