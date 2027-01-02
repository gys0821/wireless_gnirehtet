package io.github.gys0821.wgni

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import java.util.Locale

// Android 13+ shares its language selection with system settings.
internal object AppLanguage {
    const val KEY = "app_language"
    val choices = mapOf(
        R.id.language_system to "",
        R.id.language_english to "en",
        R.id.language_chinese to "zh-CN",
        R.id.language_korean to "ko"
    )

    fun selected(context: Context): String {
        if (Build.VERSION.SDK_INT >= 33) {
            val locales = context.getSystemService(LocaleManager::class.java)!!.applicationLocales
            return when (locales[0]?.language) {
                "en" -> "en"
                "zh" -> "zh-CN"
                "ko" -> "ko"
                else -> ""
            }
        }
        return context.getSharedPreferences("choices", Context.MODE_PRIVATE)
            .getString(KEY, null)?.takeIf { it in choices.values }.orEmpty()
    }

    fun select(activity: Activity, choice: Int) {
        val tag = choices[choice] ?: return
        if (tag == selected(activity)) return
        if (Build.VERSION.SDK_INT >= 33) {
            activity.getSystemService(LocaleManager::class.java)!!.applicationLocales =
                LocaleList.forLanguageTags(tag)
        } else {
            activity.getSharedPreferences("choices", Context.MODE_PRIVATE).edit().putString(KEY, tag).apply()
            activity.recreate()
        }
    }

    fun localized(base: Context): Context {
        val tag = selected(base)
        if (tag.isEmpty()) return base
        val locale = Locale.forLanguageTag(tag)
        if (base.resources.configuration.locales[0] == locale) return base
        return base.createConfigurationContext(Configuration().apply { setLocale(locale) })
    }
}

abstract class WgniActivity : Activity() {
    private var initialLanguage = ""

    override fun attachBaseContext(base: Context) {
        initialLanguage = AppLanguage.selected(base)
        super.attachBaseContext(if (Build.VERSION.SDK_INT < 33) AppLanguage.localized(base) else base)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
        }
    }

    protected fun showScreen(layout: Int) {
        val singleColumn = layout == R.layout.settings_bluetooth || layout == R.layout.settings_language
        val frame = ScreenFrame(this, singleColumn)
        layoutInflater.inflate(layout, frame, true)
        setContentView(frame)
    }

    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT < 33 && initialLanguage != AppLanguage.selected(this)) recreate()
    }
}
