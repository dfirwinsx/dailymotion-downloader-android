package com.dailymotiondownloader.android.data

import android.content.Context

data class AppSettingsData(
    val url: String = AppSettings.DefaultUrl,
    val remuxToMp4: Boolean = true,
    val openWhenDone: Boolean = false,
    val treeUri: String? = null,
    val treeName: String? = null,
    val concurrency: Int = 8,
)

/** Small SharedPreferences-backed settings store (the Android counterpart of settings.json). */
class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AppSettingsData {
        val url = prefs.getString(KEY_URL, null)?.trim().takeUnless { it.isNullOrEmpty() } ?: DefaultUrl
        val concurrency = prefs.getInt(KEY_CONCURRENCY, 8).coerceIn(1, 16)
        val treeUri = prefs.getString(KEY_TREE_URI, null)
        val treeName = prefs.getString(KEY_TREE_NAME, null)
        return AppSettingsData(
            url = url,
            remuxToMp4 = prefs.getBoolean(KEY_REMUX, true),
            openWhenDone = prefs.getBoolean(KEY_OPEN_WHEN_DONE, false),
            treeUri = treeUri,
            treeName = treeName,
            concurrency = concurrency,
        )
    }

    fun save(data: AppSettingsData) {
        prefs.edit()
            .putString(KEY_URL, data.url)
            .putBoolean(KEY_REMUX, data.remuxToMp4)
            .putBoolean(KEY_OPEN_WHEN_DONE, data.openWhenDone)
            .putString(KEY_TREE_URI, data.treeUri)
            .putString(KEY_TREE_NAME, data.treeName)
            .putInt(KEY_CONCURRENCY, data.concurrency)
            .apply()
    }

    companion object {
        const val DefaultUrl = "https://www.dailymotion.com/video/xc1j2zu"

        private const val PREFS_NAME = "settings"
        private const val KEY_URL = "url"
        private const val KEY_REMUX = "remuxToMp4"
        private const val KEY_OPEN_WHEN_DONE = "openWhenDone"
        private const val KEY_TREE_URI = "treeUri"
        private const val KEY_TREE_NAME = "treeName"
        private const val KEY_CONCURRENCY = "concurrency"
    }
}
