package com.gamepilot

import java.util.UUID

/** Distinct profiles can share one installation only by explicit enrollment.
 * Game policies and the regional book follow gameId. Secrets, completion,
 * learning and execution stay with the selected player. */
internal object AccountProfiles {
    private val token = Regex("[0-9a-f]{32}")
    private val uid = Regex("[A-Za-z0-9_-]{5,32}")
    fun validId(value: String) = uid.matches(value)

    fun validate(profiles: List<GameProfile>) {
        val byId = profiles.associateBy { it.id }
        require(byId.size==profiles.size) { "Duplicate account profile" }
        val tokens = mutableSetOf<String>()
        for (p in profiles) {
            require(p.id in 1..1_000_000 && p.gameId>0)
            if (p.editionCode.isNotEmpty()) Edition(p.gameId,p.editionCode)
            require(p.realm.length<=80 && p.realm.none(Char::isISOControl))
            if (!p.secondary) {
                require(p.accountToken.isEmpty())
                continue
            }
            val base=requireNotNull(byId[p.gameId]) { "Missing primary profile" }
            require(!base.secondary && p.id>GameRoster.titles.size && p.id>p.gameId)
            require(token.matches(p.accountToken) && tokens.add(p.accountToken)) { "Invalid account token" }
            require(p.packageName.isNotBlank() && base.packageName==p.packageName) {
                "All accounts for this installation must keep the original Android package"
            }
        }
    }

    fun create(profiles: List<GameProfile>, parent: GameProfile, label: String, realm: String, edition: Edition): GameProfile {
        validate(profiles)
        require(!parent.secondary && parent in profiles && parent.packageName.isNotBlank())
        require(edition.id==parent.gameId)
        require(profiles.none { it.packageName==parent.packageName && it.gameId!=parent.id }) {
            "Another title already uses this Android package"
        }
        val nickname=label.trim()
        require(nickname.length in 1..60 && nickname.none(Char::isISOControl)) { "Enter a short account name" }
        val title=parent.displayTitle+" · "+nickname
        require(profiles.none { it.title.equals(title,true) }) { "Choose a distinct name" }
        val p=parent.copy(id=maxOf(GameRoster.titles.size,profiles.maxOf { it.id })+1,title=title,
            enabled=false,actions=emptyList(),adaptive=true,maxMinutes=0,realm=realm.trim(),
            accountToken=UUID.randomUUID().toString().replace("-",""),editionCode=edition.server)
        validate(profiles+p)
        return p
    }

    fun routable(target: GameProfile, group: List<GameProfile>, expected: (GameProfile)->String?): Boolean {
        if (target !in group || target.packageName.isBlank()) return false
        if (group.size==1) return !target.secondary
        if (group.any { it.gameId!=target.gameId || it.packageName!=target.packageName }) return false
        if (runCatching { validate(group) }.isFailure) return false
        val ids=group.map { expected(it) ?: return false }
        return ids.all(::validId) && ids.distinct().size==group.size
    }
}
