package com.fomokiller

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

object NotificationStorage {
    private const val TAG = "NotificationStorage"
    private const val DIR_NAME = "held_notifications"
    private const val TMP_SUFFIX = ".tmp"

    private fun getStorageDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private fun hashKey(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun legacySanitizeKey(key: String): String {
        return Base64.encodeToString(key.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)
    }

    fun save(context: Context, held: FomoNotificationService.HeldNotif) {
        try {
            val dir = getStorageDir(context)
            val targetName = hashKey(held.key)
            val targetFile = File(dir, targetName)
            val tmpFile = File(dir, "$targetName$TMP_SUFFIX")
            val json = JSONObject().apply {
                put("packageName", held.packageName)
                put("tag", held.tag ?: JSONObject.NULL)
                put("id", held.id)
                put("key", held.key)
                put("originalChannelId", held.originalChannelId ?: JSONObject.NULL)
                put("title", held.title)
                put("text", held.text)
                put("whenTime", held.whenTime)
                put("isSilent", held.isSilent)
            }
            tmpFile.writeText(json.toString(), Charsets.UTF_8)
            if (!tmpFile.renameTo(targetFile)) {
                if (targetFile.exists()) {
                    targetFile.delete()
                }
                if (!tmpFile.renameTo(targetFile)) {
                    targetFile.writeText(json.toString(), Charsets.UTF_8)
                    tmpFile.delete()
                }
            }
            // Nettoyer un éventuel ancien fichier Base64 pour la même clé
            val legacyFile = File(dir, legacySanitizeKey(held.key))
            if (legacyFile.exists()) {
                legacyFile.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save notification: ${e.message}")
        }
    }

    fun remove(context: Context, key: String) {
        try {
            val dir = getStorageDir(context)
            val hashedFile = File(dir, hashKey(key))
            if (hashedFile.exists()) {
                hashedFile.delete()
            }
            val legacyFile = File(dir, legacySanitizeKey(key))
            if (legacyFile.exists()) {
                legacyFile.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove notification: ${e.message}")
        }
    }

    fun clear(context: Context) {
        try {
            val dir = getStorageDir(context)
            dir.listFiles()?.forEach { it.delete() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear notifications: ${e.message}")
        }
    }

    fun loadAll(context: Context): List<FomoNotificationService.HeldNotif> {
        val result = mutableListOf<FomoNotificationService.HeldNotif>()
        try {
            val dir = getStorageDir(context)
            val files = dir.listFiles() ?: return result
            for (file in files) {
                if (file.name.endsWith(TMP_SUFFIX)) {
                    file.delete()
                    continue
                }
                try {
                    val content = file.readText(Charsets.UTF_8)
                    val json = JSONObject(content)
                    val pkg = json.getString("packageName")
                    val tag = if (json.isNull("tag")) null else json.getString("tag")
                    val id = json.getInt("id")
                    val key = json.getString("key")
                    val channelId = if (json.isNull("originalChannelId")) null else json.getString("originalChannelId")
                    val title = json.optString("title", "")
                    val text = json.optString("text", "")
                    val whenTime = json.optLong("whenTime", System.currentTimeMillis())
                    val isSilent = json.optBoolean("isSilent", false)

                    result.add(
                        FomoNotificationService.HeldNotif(
                            packageName = pkg,
                            tag = tag,
                            id = id,
                            notification = null,
                            key = key,
                            originalChannelId = channelId,
                            title = title,
                            text = text,
                            whenTime = whenTime,
                            isSilent = isSilent
                        )
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to read notification file ${file.name}: ${e.message}")
                    file.delete()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load notifications: ${e.message}")
        }
        return result
    }
}
