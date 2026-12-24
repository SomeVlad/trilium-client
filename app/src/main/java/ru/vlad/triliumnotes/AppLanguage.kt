package ru.vlad.triliumnotes

import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.annotation.StringRes
import androidx.core.content.edit
import ru.vlad.triliumnotes.capture.QuickNoteWidget
import java.util.Locale

class TriliumApplication : Application() {
    // Read the system service at configuration boundaries, never per string.
    @Volatile internal var languageOverride: String? = null

    private var widgetLanguage: String? = null

    override fun onCreate() {
        super.onCreate()
        AppLanguage.migrate(this)
        languageOverride = AppLanguage.overrideFor(this)
        widgetLanguage = AppLanguage.language(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        languageOverride = AppLanguage.overrideFor(this)
        val language = AppLanguage.language(this)
        if (widgetLanguage != language) {
            widgetLanguage = language
            QuickNoteWidget.updateAll(this)
        }
    }
}

object AppLanguage {
    private val supported = setOf("ru", "en")

    fun preference(context: Context): String? =
        context.getSystemService(LocaleManager::class.java).applicationLocales[0]?.language

    internal fun overrideFor(context: Context): String? {
        // Android may move a supported secondary language ahead of the primary.
        // Our automatic choice uses only the primary language and defaults to Russian.
        val manager = context.getSystemService(LocaleManager::class.java)
        manager.applicationLocales[0]?.language?.takeIf { it in supported }?.let { return it }
        val system: LocaleList? = manager.systemLocales
        val primary = system?.get(0)?.language ?: return null
        return "ru".takeIf { primary !in supported }
    }

    internal fun migrate(context: Context) {
        val prefs = context.getSharedPreferences("app-language", Context.MODE_PRIVATE)
        val old = prefs.getString("language", null) ?: return
        if (old in supported && preference(context) == null) {
            select(context, old)
            if (preference(context) != old) return
        }
        prefs.edit { remove("language") }
    }

    fun select(context: Context, language: String?) {
        require(language == null || language in supported)
        val manager = context.getSystemService(LocaleManager::class.java)
        val locales = if (language == null) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(language)
        if (manager.applicationLocales != locales) manager.applicationLocales = locales
        (context.applicationContext as? TriliumApplication)?.languageOverride = language ?: overrideFor(context)
    }

    fun language(context: Context): String =
        (context.applicationContext as? TriliumApplication)?.languageOverride
            ?: resolve(context.resources.configuration.locales[0] ?: Locale.ROOT)

    fun resolve(locale: Locale): String = if (locale.language == "en") "en" else "ru"

    fun context(context: Context): Context {
        val language = language(context)
        if (context.resources.configuration.locales[0]?.language == language) return context
        return context.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(language)) })
    }

    fun get(context: Context, @StringRes id: Int, vararg args: Any): String {
        val localized = this.context(context)
        return if (args.isEmpty()) localized.getString(id) else localized.getString(id, *args)
    }
}
