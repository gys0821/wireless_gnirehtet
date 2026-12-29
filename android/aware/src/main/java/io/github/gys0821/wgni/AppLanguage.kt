package io.github.gys0821.wgni

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.view.View
import android.view.WindowInsets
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

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && BuildConfig.APP_ROUTES) OpenVpnClipboard.onFocus(this)
    }

    protected fun showScreen(layout: Int) {
        setContentView(layout)
        val root = findViewById<View>(R.id.root)
        val maxWidth = (600 * resources.displayMetrics.density).toInt()
        root.setOnApplyWindowInsetsListener { view, insets ->
            val edges = insets.getInsets(WindowInsets.Type.systemBars() or
                WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            val margin = ((view.width - edges.left - edges.right - maxWidth) / 2).coerceAtLeast(0)
            view.setPadding(edges.left + margin, edges.top, edges.right + margin, edges.bottom)
            insets
        }
        root.addOnLayoutChangeListener { view, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) view.requestApplyInsets()
        }
    }

    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT < 33 && initialLanguage != AppLanguage.selected(this)) recreate()
    }
}
