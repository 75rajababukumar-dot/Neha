package com.rajababu.neha

enum class Emotion {
    HAPPY, SAD, CRYING, ANGRY, SHY;

    companion object {
        private val TAG = Regex("\\[\\s*(HAPPY|SAD|CRYING|ANGRY|SHY)\\s*]", RegexOption.IGNORE_CASE)

        fun from(s: String?): Emotion? {
            if (s == null) return null
            return values().firstOrNull { it.name.equals(s.trim().trim('[', ']'), ignoreCase = true) }
        }

        /** Pulls the last [TAG] out of [text] and returns it together with the text minus every tag. */
        fun extract(text: String): Pair<Emotion?, String> {
            var found: Emotion? = null
            TAG.findAll(text).forEach { found = from(it.groupValues[1]) }
            return found to TAG.replace(text, "").trim()
        }
    }
}
