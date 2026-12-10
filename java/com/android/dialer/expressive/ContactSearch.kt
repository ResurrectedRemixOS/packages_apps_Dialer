/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License
 */

package com.android.dialer.expressive

import android.telephony.PhoneNumberUtils
import android.util.LruCache
import java.text.Normalizer
import java.util.Locale

private val DIALABLE_QUERY = Regex("[0-9+*#()./\\- ]+")
private val COMBINING_MARKS = Regex("\\p{Mn}+")
private val WORD_SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

private const val RANK_NAME_PREFIX = 0
private const val RANK_WORD_PREFIX = 1
private const val RANK_NAME_CONTAINS = 2
private const val RANK_NUMBER = 3
private const val RANK_KEYPAD_LETTERS = 4

private val foldedNames = LruCache<String, String>(4096)

internal class SearchQuery(query: String) {
    private val trimmed = query.trim()
    private val needle = foldForSearch(trimmed)
    private val tokens = needle.split(WORD_SEPARATORS).filter(String::isNotEmpty)
    private val digits = if (DIALABLE_QUERY.matches(trimmed)) PhoneNumberUtils.normalizeNumber(trimmed) else ""
    val isEmpty: Boolean get() = trimmed.isEmpty()

    fun rank(name: String, number: String): Int? {
        if (trimmed.isEmpty()) return RANK_NAME_PREFIX
        val folded = foldedNames.get(name) ?: foldForSearch(name).also { foldedNames.put(name, it) }
        if (folded.startsWith(needle)) return RANK_NAME_PREFIX
        if (tokens.isNotEmpty()) {
            val words = folded.split(WORD_SEPARATORS).filter(String::isNotEmpty)
            if (tokens.all { token -> words.any { it.startsWith(token) } }) return RANK_WORD_PREFIX
        }
        if (folded.contains(needle)) return RANK_NAME_CONTAINS
        if (digits.isEmpty()) return null
        if (PhoneNumberUtils.normalizeNumber(number).contains(digits)) return RANK_NUMBER
        if (PhoneNumberUtils.convertKeypadLettersToDigits(folded).filter(Char::isDigit).contains(digits)) return RANK_KEYPAD_LETTERS
        return null
    }

    fun matches(name: String, number: String): Boolean = rank(name, number) != null
}

internal fun searchPeople(people: List<Person>, query: String): List<Person> {
    if (query.isBlank()) return people
    val search = SearchQuery(query)
    return people.mapNotNull { person -> search.rank(person.name, person.number)?.let { person to it } }
        .sortedBy { it.second }
        .map { it.first }
}

private fun foldForSearch(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFD).replace(COMBINING_MARKS, "").lowercase(Locale.ROOT)
