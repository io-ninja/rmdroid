package id.rmdroid.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import id.rmdroid.app.data.ActionLogStore

class RmdroidApp : Application() {

    override fun onCreate() {
        super.onCreate()
        ActionLogStore.init(this)
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return

            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                getString(R.string.channel_service_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_service_desc)
                setShowBadge(false)
            }

            val approvalChannel = NotificationChannel(
                CHANNEL_APPROVAL,
                getString(R.string.channel_approval_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.channel_approval_desc)
                enableVibration(true)
            }

            nm.createNotificationChannel(serviceChannel)
            nm.createNotificationChannel(approvalChannel)
        }
    }

    companion object {
        const val CHANNEL_SERVICE = "rmdroid_service"
        const val CHANNEL_APPROVAL = "rmdroid_approval"
    }
}
