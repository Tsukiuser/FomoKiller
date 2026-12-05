package com.fomokiller

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

class FomoNotificationService : NotificationListenerService() {

    companion object {
        private const val TAG = "FomoKiller"
        const val CHANNEL_DEFAULT_ID = "fomo_recovered_default"
        const val CHANNEL_SILENT_ID = "fomo_recovered_silent"
        const val ACTION_STATE_CHANGED = "com.fomokiller.STATE_CHANGED"
        const val ACTION_REQUEST_APPLY_MODE = "com.fomokiller.REQUEST_APPLY_MODE"
        @Volatile
        var instance: FomoNotificationService? = null

        fun triggerApplyMode(context: Context) {
            val s = instance
            if (s != null) {
                s.applyCurrentMode()
            } else {
                try {
                    val intent = Intent(context, FomoNotificationService::class.java).apply {
                        action = ACTION_REQUEST_APPLY_MODE
                    }
                    context.startService(intent)
                } catch (e: Exception) {
                    Log.w(TAG, "startService non autorisé ou échoué: ${e.message}")
                }
                try {
                    val componentName = ComponentName(context, FomoNotificationService::class.java)
                    NotificationListenerService.requestRebind(componentName)
                } catch (e: Exception) {
                    Log.w(TAG, "requestRebind échoué: ${e.message}")
                }
            }
        }
    }

    private val heldNotifications = ConcurrentHashMap<String, HeldNotif>()

    data class HeldNotif(
        val packageName: String,
        val tag: String?,
        val id: Int,
        val notification: Notification?,
        val key: String,
        val originalChannelId: String? = null,
        val title: String = "",
        val text: String = "",
        val whenTime: Long = System.currentTimeMillis(),
        val isSilent: Boolean = false
    )

    override fun onCreate() {
        super.onCreate()
        AppState.init(applicationContext)
        createNotificationChannels()
        loadPersistedNotifications()
        Log.d(TAG, "onCreate — service créé")
    }

    private fun loadPersistedNotifications() {
        try {
            val list = NotificationStorage.loadAll(this)
            for (held in list) {
                heldNotifications[held.key] = held
            }
            Log.d(TAG, "Notifications persistées rechargées: ${heldNotifications.size}")
        } catch (e: Exception) {
            Log.e(TAG, "Erreur chargement notifications: ${e.message}")
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            // Canal par défaut (avec son/vibration)
            val defaultChannel = NotificationChannel(
                CHANNEL_DEFAULT_ID,
                "Notifications restaurées",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifications qui ont été temporairement bloquées"
            }
            nm.createNotificationChannel(defaultChannel)

            // Canal silencieux (pour préserver le silence des notifications d'origine discrètes)
            val silentChannel = NotificationChannel(
                CHANNEL_SILENT_ID,
                "Notifications restaurées (Silencieuses)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Notifications silencieuses restaurées"
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(silentChannel)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) instance = null
        Log.d(TAG, "onDestroy — service détruit")
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.d(TAG, "onListenerConnected — prêt")
        Handler(Looper.getMainLooper()).postDelayed({
            applyCurrentMode()
        }, 500)
        sendBroadcast(Intent(ACTION_STATE_CHANGED).apply { setPackage(packageName) })
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance == this) instance = null
        Log.d(TAG, "onListenerDisconnected")
        sendBroadcast(Intent(ACTION_STATE_CHANGED).apply { setPackage(packageName) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REQUEST_APPLY_MODE) {
            applyCurrentMode()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return

        // 1. Si c'est notre propre application, ignorer sans intercepter
        if (pkg == packageName) return

        // 2. Ne jamais bloquer les notifications ongoing / permanentes (appels, lecteur musique, GPS, etc.)
        if (sbn.isOngoing) return

        val (title, text) = NotificationTextExtractor.extractFullText(sbn)
        val shouldBlock = AppState.shouldBlockNotification(pkg, title, text)

        Log.d(TAG, "onNotificationPosted: $pkg — bloquer: $shouldBlock — mode: ${AppState.currentMode}")

        if (shouldBlock) {
            holdAndCancel(sbn)
        } else {
            heldNotifications.remove(sbn.key)
            NotificationStorage.remove(this, sbn.key)
        }
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int
    ) {
        sbn ?: return
        // Ignorer la suppression si elle a été déclenchée par cancelNotification() du listener
        if (reason == REASON_LISTENER_CANCEL || reason == REASON_LISTENER_CANCEL_ALL) {
            return
        }
        // Si l'application émettrice ou l'utilisateur supprime la notification à la source (ex: message lu sur le Web),
        // on la retire de notre rétention pour ne pas la restaurer inutilement plus tard.
        heldNotifications.remove(sbn.key)
        NotificationStorage.remove(this, sbn.key)
        Log.d(TAG, "Notification retirée de la source (reason=$reason): ${sbn.key}")
    }

    fun applyCurrentMode() {
        Log.d(TAG, "applyCurrentMode — mode: ${AppState.currentMode}")
        try {
            when (AppState.currentMode) {
                FomoMode.OFF -> releaseAllHeld()
                else -> {
                    val active = try {
                        activeNotifications
                    } catch (e: Exception) {
                        Log.e(TAG, "Erreur lecture activeNotifications: ${e.message}")
                        null
                    } ?: return

                    Log.d(TAG, "Analyse de ${active.size} notifications actives")
                    for (sbn in active) {
                        val pkg = sbn.packageName ?: continue
                        if (pkg == packageName) continue
                        if (sbn.isOngoing) continue
                        
                        // Si déjà en mémoire, on ne traite pas à nouveau
                        if (heldNotifications.containsKey(sbn.key)) continue

                        val (title, text) = NotificationTextExtractor.extractFullText(sbn)

                        if (AppState.shouldBlockNotification(pkg, title, text)) {
                            Log.d(TAG, "Interception notif: $pkg")
                            holdAndCancel(sbn)
                        }
                    }
                    // Relâche ce qui n'est plus censé être bloqué suite au changement de mode
                    releaseNowAllowed()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Erreur applyCurrentMode: ${e.message}")
        }
    }

    private fun isNotificationSilent(notification: Notification, channelId: String?): Boolean {
        val originalChannel = channelId?.lowercase() ?: ""
        if (originalChannel.contains("silent") || originalChannel.contains("quiet") || originalChannel.contains("discret")) {
            return true
        }
        return (notification.defaults and Notification.DEFAULT_SOUND == 0) &&
                (notification.defaults and Notification.DEFAULT_VIBRATE == 0) &&
                notification.sound == null &&
                notification.vibrate == null
    }

    private fun holdAndCancel(sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return
        val channelId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) sbn.notification.channelId else null
        val (title, text) = NotificationTextExtractor.extractFullText(sbn)
        val silent = isNotificationSilent(sbn.notification, channelId)

        val whenTime = if (sbn.notification.`when` > 0L) sbn.notification.`when` else sbn.postTime

        val held = HeldNotif(
            packageName = pkg,
            tag = sbn.tag,
            id = sbn.id,
            notification = sbn.notification,
            key = sbn.key,
            originalChannelId = channelId,
            title = title,
            text = text,
            whenTime = whenTime,
            isSilent = silent
        )
        heldNotifications[sbn.key] = held
        NotificationStorage.save(this, held)

        try {
            cancelNotification(sbn.key)
            Log.d(TAG, "Notification supprimée de la barre d'état: $pkg")
        } catch (e: Exception) {
            Log.e(TAG, "Echec suppression: ${e.message}")
        }
    }

    private fun releaseAllHeld() {
        if (heldNotifications.isEmpty()) return
        Log.d(TAG, "Relâchement total: ${heldNotifications.size} notifications")
        val toRelease = heldNotifications.values.toList()
        
        // On vide la mémoire et le stockage persistant car la session est terminée (mode OFF)
        heldNotifications.clear()
        NotificationStorage.clear(this)
        
        if (AppState.reDisplayNotifications) {
            for (held in toRelease) {
                repostNotification(held)
            }
        } else {
            Log.d(TAG, "Restauration désactivée par les paramètres (reDisplayNotifications = false)")
        }
    }

    private fun releaseNowAllowed() {
        val keysToRemove = heldNotifications.filter { entry ->
            val held = entry.value
            !AppState.shouldBlockNotification(held.packageName, held.title, held.text)
        }.keys
        if (keysToRemove.isEmpty()) return
        
        Log.d(TAG, "Relâchement partiel: ${keysToRemove.size} notifications")
        for (key in keysToRemove) {
            val held = heldNotifications.remove(key)
            NotificationStorage.remove(this, key)
            if (held != null && AppState.reDisplayNotifications) {
                repostNotification(held)
            }
        }
    }

    private fun determineChannelId(held: HeldNotif): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && held.isSilent) {
            return CHANNEL_SILENT_ID
        }
        return CHANNEL_DEFAULT_ID
    }

    private fun drawableToBitmap(drawable: Drawable, maxSize: Int = 128): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val width = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth.coerceAtMost(maxSize) else maxSize
        val height = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight.coerceAtMost(maxSize) else maxSize
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    private fun buildRestoredNotification(
        held: HeldNotif,
        appLabel: String,
        includeActions: Boolean
    ): Notification {
        val pm = packageManager
        val targetChannelId = determineChannelId(held)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, targetChannelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notif = held.notification
        val extras = notif?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            ?: held.title.takeIf { it.isNotBlank() }
            ?: appLabel
        val text = held.text.takeIf { it.isNotBlank() }
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: ""

        builder.setContentTitle(title)
            .setContentText(text)
            .setSubText(appLabel)
            .setWhen(held.whenTime)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setGroup("fomo_group_${held.packageName}")

        if (text.isNotBlank()) {
            builder.setStyle(Notification.BigTextStyle().bigText(text))
        }

        // Small icon : convertir l'Icon d'origine en Bitmap pour éviter les rejets cross-package
        val smallIconBitmap = try {
            notif?.smallIcon?.loadDrawable(this)?.let { drawableToBitmap(it, 96) }
        } catch (_: Exception) {
            null
        }
        if (smallIconBitmap != null) {
            builder.setSmallIcon(Icon.createWithBitmap(smallIconBitmap))
        } else {
            builder.setSmallIcon(R.drawable.ic_tile_fomo)
        }

        // Large icon : avatar d'origine sinon icône de l'application d'origine (jamais celle de FomoKiller)
        val largeIconBitmap = try {
            notif?.getLargeIcon()?.loadDrawable(this)?.let { drawableToBitmap(it, 192) }
                ?: drawableToBitmap(pm.getApplicationIcon(held.packageName), 192)
        } catch (_: Exception) {
            null
        }
        if (largeIconBitmap != null) {
            builder.setLargeIcon(largeIconBitmap)
        }

        if (notif != null) {
            builder.setContentIntent(notif.contentIntent)
            builder.setDeleteIntent(notif.deleteIntent)
            if (includeActions) {
                notif.actions?.forEach { action ->
                    builder.addAction(action)
                }
            }
        } else {
            // Notification rechargée depuis le disque après redémarrage du service
            val launchIntent = pm.getLaunchIntentForPackage(held.packageName)
            if (launchIntent != null) {
                val pi = PendingIntent.getActivity(
                    this,
                    held.packageName.hashCode(),
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.setContentIntent(pi)
            }
        }

        return builder.build()
    }

    private fun repostNotification(held: HeldNotif) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val pm = packageManager

        // Récupération du nom de l'app d'origine
        val appLabel: String = try {
            val appInfo = pm.getApplicationInfo(held.packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            repostSimple(held) // Fallback si l'app a été désinstallée entre temps
            return
        }

        // Tag composite unique prévenant toute collision d'ID entre applications distinctes
        val uniqueTag = "fomo_${held.packageName}_${held.tag ?: ""}"

        try {
            val built = buildRestoredNotification(held, appLabel, includeActions = true)
            nm.notify(uniqueTag, held.id, built)
            Log.d(TAG, "Notification relâchée avec tag unique: $uniqueTag (id: ${held.id})")
        } catch (e: Exception) {
            Log.w(TAG, "Renvoi avec actions échoué (${e.message}), nouvelle tentative sans actions")
            try {
                val builtWithoutActions = buildRestoredNotification(held, appLabel, includeActions = false)
                nm.notify(uniqueTag, held.id, builtWithoutActions)
                Log.d(TAG, "Notification relâchée sans actions: $uniqueTag (id: ${held.id})")
            } catch (e2: Exception) {
                Log.e(TAG, "Erreur lors du renvoi complet: ${e2.message}")
                repostSimple(held)
            }
        }
    }

    private fun repostSimple(held: HeldNotif) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val targetChannelId = determineChannelId(held)
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, targetChannelId)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val title = held.title.takeIf { it.isNotBlank() } ?: held.packageName
            val text = held.text.takeIf { it.isNotBlank() } ?: getString(R.string.msg_restored)
            builder.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_tile_fomo)
                .setAutoCancel(true)

            val uniqueTag = "fomo_${held.packageName}_${held.tag ?: ""}"
            nm.notify(uniqueTag, held.id, builder.build())
        } catch (e: Exception) {
            Log.e(TAG, "Echec total repostSimple: ${e.message}")
        }
    }
}
