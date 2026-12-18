package com.sonarpresence.recorder

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** App language: follow the phone, or force English or Arabic. */
object AppLocale {
    private const val PREFS = "app_prefs"
    private const val KEY = "lang"

    /** "" (phone language), "en" or "ar". */
    fun get(ctx: Context): String = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""

    fun set(ctx: Context, lang: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, lang).apply()
    }

    /** The language actually shown: "ar" or "en". */
    fun effective(ctx: Context): String {
        val l = get(ctx).ifEmpty { Locale.getDefault().language }
        return if (l == "ar") "ar" else "en"
    }

    fun wrap(base: Context): Context {
        val lang = get(base)
        if (lang.isEmpty()) return base
        val locale = Locale.forLanguageTag(lang)
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(locale)
        cfg.setLayoutDirection(locale)
        return base.createConfigurationContext(cfg)
    }
}
