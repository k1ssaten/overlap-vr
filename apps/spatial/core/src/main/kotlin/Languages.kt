package io.github.haor.overlap.core

import java.util.Locale

/**
 * The language of the app for [locale]: its tag in the settings and in the news of a version. Those
 * who read Traditional Chinese are in Taiwan, Hong Kong and Macau, or have chosen the script.
 */
fun appLanguage(locale: Locale): String =
    when {
        locale.language != "zh" -> locale.language
        locale.script == "Hant" -> "zh-Hant"
        locale.script.isEmpty() && locale.country in setOf("TW", "HK", "MO") -> "zh-Hant"
        else -> "zh-Hans"
    }
