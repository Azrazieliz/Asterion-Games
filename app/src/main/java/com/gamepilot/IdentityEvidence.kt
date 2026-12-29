package com.gamepilot

import java.text.Normalizer

/** An observation can block interaction immediately. Linking an ID or lifting
 * a block requires independent, consistent evidence within one foreground visit. */
internal class IdentityEvidence {
    enum class Decision { NONE, CONFLICT, CANDIDATE, CONFIRMED }
    data class Result(val decision: Decision, val player: String? = null)
    private var candidate: String? = null
    private var since = 0L
    private var latest = Long.MIN_VALUE

    fun inspect(labels: List<String>, at: Long, now: Long, linked: String?): Result {
        if (at <= latest || at > now || now - at > 3000) return Result(Decision.NONE)
        latest = at
        val ids = identifiers(labels)
        if (ids.isEmpty()) return Result(Decision.NONE)
        val uid = ids.singleOrNull()
        if (uid == null || linked != null && uid != linked) {
            candidate = null
            return Result(Decision.CONFLICT)
        }
        if (candidate != uid || at - since > 10_000) {
            candidate = uid
            since = at
        }
        if (at - since < 900) return Result(Decision.CANDIDATE)
        candidate = null
        return Result(Decision.CONFIRMED, uid)
    }

    companion object {
        private const val PREFIX = """(?:player\s*id|account\s*id|user\s*id|uid|ユーザー\s*id|玩家\s*id)"""
        private const val VALUE = """([A-Za-z0-9_-]{5,32})(?![A-Za-z0-9_-])"""
        private val explicit = Regex("""(?i)(?<![a-z0-9_])$PREFIX(?:\s*[:#]\s*|\s+)$VALUE""")
        private val split = Regex("""(?i)^$PREFIX\s*[:#]?$""")
        private val token = Regex(VALUE)
        private val profile = Regex("""(?i)^(?:profile|my account|プロフィール|个人信息)$""")
        private val plain = Regex("""(?i)^id\s*[:#]\s*$VALUE$""")

        fun identifiers(labels: List<String>): Set<String> {
            val lines = labels.map { Normalizer.normalize(it.trim(), Normalizer.Form.NFKC) }
            val onProfile = lines.any(profile::matches)
            return buildSet {
                lines.forEachIndexed { index, text ->
                    explicit.findAll(text).forEach { add(it.groupValues[1]) }
                    // Do not concatenate an unrelated button or paragraph into an identifier.
                    if (split.matches(text)) lines.getOrNull(index + 1)?.let { value ->
                        if (token.matches(value) && value.any(Char::isDigit)) add(value)
                    }
                    if (onProfile) plain.matchEntire(text)?.let { add(it.groupValues[1]) }
                }
            }
        }
    }
}
