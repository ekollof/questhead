package org.questhead.spatial

import android.content.res.Configuration
import java.util.Locale

/**
 * Locale keyboard layouts shared by the QuestHead IME service.
 * One locale's letter/symbol block. [digits] and the symbol keys are
 * (unshifted, shifted) glyph pairs; letters shift to uppercase.
 */
internal data class KbChar(val normal: Char, val shifted: Char, val weight: Float = 1f)

internal data class KbLayout(
    val name: String,
    val digits: List<Pair<Char, Char>>,
    val rowTop: List<KbChar>,
    val rowMid: List<KbChar>,
    val rowBot: List<KbChar>,
)

private fun letters(s: String): List<KbChar> =
    s.map { KbChar(it, it.uppercaseChar()) }

internal val LAYOUTS = listOf(
    KbLayout(
        name = "English (US)",
        digits = listOf(
            '`' to '~', '1' to '!', '2' to '@', '3' to '#', '4' to '$', '5' to '%',
            '6' to '^', '7' to '&', '8' to '*', '9' to '(', '0' to ')',
            '-' to '_', '=' to '+',
        ),
        rowTop = letters("qwertyuiop") +
            listOf(KbChar('[', '{'), KbChar(']', '}'), KbChar('\\', '|', 1.5f)),
        rowMid = letters("asdfghjkl") + listOf(KbChar(';', ':'), KbChar('\'', '"')),
        rowBot = letters("zxcvbnm") +
            listOf(KbChar(',', '<'), KbChar('.', '>'), KbChar('/', '?')),
    ),
    KbLayout(
        name = "English (UK)",
        digits = listOf(
            '`' to '~', '1' to '!', '2' to '"', '3' to '#', '4' to '$', '5' to '%',
            '6' to '^', '7' to '&', '8' to '*', '9' to '(', '0' to ')',
            '-' to '_', '=' to '+',
        ),
        rowTop = letters("qwertyuiop") +
            listOf(KbChar('[', '{'), KbChar(']', '}'), KbChar('#', '~', 1.5f)),
        rowMid = letters("asdfghjkl") + listOf(KbChar(';', ':'), KbChar('\'', '@')),
        rowBot = letters("zxcvbnm") +
            listOf(KbChar(',', '<'), KbChar('.', '>'), KbChar('/', '?')),
    ),
    KbLayout(
        name = "Deutsch",
        digits = listOf(
            '^' to '`', '1' to '!', '2' to '"', '3' to '§', '4' to '$', '5' to '%',
            '6' to '&', '7' to '/', '8' to '(', '9' to ')', '0' to '=',
            'ß' to '?', '-' to '_',
        ),
        rowTop = letters("qwertzuio") + letters("p") +
            listOf(KbChar('ü', 'Ü'), KbChar('+', '*')),
        rowMid = letters("asdfghjkl") + listOf(KbChar('ö', 'Ö'), KbChar('ä', 'Ä')),
        rowBot = letters("yxcvbnm") +
            listOf(KbChar(',', ';'), KbChar('.', ':'), KbChar('-', '_')),
    ),
    KbLayout(
        name = "Français",
        digits = listOf(
            '&' to '1', 'é' to '2', '"' to '3', '\'' to '4', '(' to '5', '-' to '6',
            'è' to '7', '_' to '8', 'ç' to '9', 'à' to '0', ')' to '°', '=' to '+',
        ),
        rowTop = letters("azertyuiop") +
            listOf(KbChar('^', '¨'), KbChar('$', '£', 1.5f)),
        rowMid = letters("qsdfghjklm") + listOf(KbChar('ù', '%')),
        rowBot = letters("wxcvbn") +
            listOf(KbChar(',', '?'), KbChar('.', ':'), KbChar('/', '!')),
    ),
)

/** Pick the layout matching the device locale (en-GB / de / fr; else en-US). */
fun layoutIndexForLocale(config: Configuration): Int =
    layoutIndexForLocale(config.locales[0])

fun layoutIndexForLocale(locale: Locale): Int =
    when {
        locale.language == "de" -> 2
        locale.language == "fr" -> 3
        locale.language == "en" && locale.country == "GB" -> 1
        else -> 0
    }
