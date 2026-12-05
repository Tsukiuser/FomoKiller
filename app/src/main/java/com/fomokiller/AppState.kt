package com.fomokiller

import android.content.Context
import android.content.SharedPreferences

enum class FomoMode {
    OFF,
    KILL_ALL,
    VIP_ONLY
}

object AppState {
    private const val PREFS_NAME = "fomokiller_prefs"
    private const val KEY_MODE = "mode"
    private const val KEY_BLOCKED_APPS = "blocked_apps"
    private const val KEY_VIP_APPS = "vip_apps"
    private const val KEY_OPEN_COUNT = "open_count"
    private const val KEY_REDISPLAY = "redisplay_notifications"
    private const val KEY_AUTO_UPDATE = "auto_update_enabled"
    private const val KEY_KEYWORDS_PREFIX = "keywords_"

    fun getKeywords(mode: FomoMode, isBlockList: Boolean): Set<String> {
        val key = "${KEY_KEYWORDS_PREFIX}${mode.name}_${if (isBlockList) "block" else "allow"}"
        return requirePrefs().getStringSet(key, emptySet())?.toSet() ?: emptySet()
    }

    fun setKeywords(mode: FomoMode, isBlockList: Boolean, keywords: Set<String>) {
        val key = "${KEY_KEYWORDS_PREFIX}${mode.name}_${if (isBlockList) "block" else "allow"}"
        requirePrefs().edit().putStringSet(key, keywords.toSet()).apply()
    }

    val ALWAYS_ALLOWED_PACKAGES = setOf(
        "com.android.phone",
        "com.android.incallui",
        "com.android.server.telecom",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.incallui",
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.android.deskclock",
        "com.google.android.deskclock",
        "com.samsung.android.app.clockpackage",
        "android",
        "com.android.systemui",
        "com.android.settings"
    )

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            synchronized(this) {
                if (prefs == null) {
                    prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                }
            }
        }
    }

    private fun requirePrefs(): SharedPreferences =
        prefs ?: throw IllegalStateException("AppState.init(context) doit être appelé avant d'accéder à AppState")

    var openCount: Int
        get() = requirePrefs().getInt(KEY_OPEN_COUNT, 0)
        set(value) = requirePrefs().edit().putInt(KEY_OPEN_COUNT, value).apply()

    var reDisplayNotifications: Boolean
        get() = requirePrefs().getBoolean(KEY_REDISPLAY, false)
        set(value) = requirePrefs().edit().putBoolean(KEY_REDISPLAY, value).apply()

    var autoUpdateEnabled: Boolean
        get() = requirePrefs().getBoolean(KEY_AUTO_UPDATE, false)
        set(value) = requirePrefs().edit().putBoolean(KEY_AUTO_UPDATE, value).apply()

    var currentMode: FomoMode
        get() {
            val raw = requirePrefs().getString(KEY_MODE, FomoMode.OFF.name) ?: FomoMode.OFF.name
            return try {
                FomoMode.valueOf(raw)
            } catch (_: IllegalArgumentException) {
                FomoMode.OFF
            }
        }
        set(value) = requirePrefs().edit().putString(KEY_MODE, value.name).apply()

    var blockedApps: Set<String>
        get() = requirePrefs().getStringSet(KEY_BLOCKED_APPS, emptySet())?.toSet() ?: emptySet()
        set(value) = requirePrefs().edit().putStringSet(KEY_BLOCKED_APPS, value.toSet()).apply()

    var vipApps: Set<String>
        get() = requirePrefs().getStringSet(KEY_VIP_APPS, emptySet())?.toSet() ?: emptySet()
        set(value) = requirePrefs().edit().putStringSet(KEY_VIP_APPS, value.toSet()).apply()

    fun shouldBlockNotification(packageName: String, title: String? = null, text: String? = null): Boolean {
        // En mode OFF, rien n'est jamais bloqué
        if (currentMode == FomoMode.OFF) return false

        if (ALWAYS_ALLOWED_PACKAGES.contains(packageName)) return false
        
        val content = "${title ?: ""} ${text ?: ""}".lowercase()
        val currentModeKeywordsAllow = getKeywords(currentMode, false)
        val currentModeKeywordsBlock = getKeywords(currentMode, true)

        // Si le contenu contient un mot "autorisé", on ne bloque jamais
        if (currentModeKeywordsAllow.any { it.isNotEmpty() && content.contains(it.lowercase()) }) {
            return false
        }
        
        // Si le contenu contient un mot "interdit", on bloque toujours
        if (currentModeKeywordsBlock.any { it.isNotEmpty() && content.contains(it.lowercase()) }) {
            return true
        }

        return when (currentMode) {
            FomoMode.OFF -> false
            FomoMode.KILL_ALL -> {
                blockedApps.contains(packageName)
            }
            FomoMode.VIP_ONLY -> {
                !vipApps.contains(packageName)
            }
        }
    }
}