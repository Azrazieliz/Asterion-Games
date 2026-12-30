package com.gamepilot

import android.content.Context

/** Remember the installation that owns pre-namespace history. Switching the
 * package or edition selects a different namespace. Returning to the original
 * installation makes its old results visible again without copying them. */
internal object LearningScope {
    const val STORE="learning_origins_v1"
    private val digestPattern=Regex("[0-9a-f]{64}")
    fun valid(value:String)=value.isEmpty() || digestPattern.matches(value)

    fun identity(game:GameProfile,edition:Edition):String {
        require(game.gameId==edition.id)
        return digest(listOf(game.id.toString(),edition.key,game.packageName,game.accountToken)
            .joinToString("") { "${it.length}:$it" })
    }
    fun select(game:GameProfile,edition:Edition,origin:String?):String {
        val scope=identity(game,edition)
        return if (!game.secondary && origin==scope) "" else scope
    }

    /** Called before any assignment changes. Unconfigured slots start with no
     * historical player evidence and must not reserve a real installation. */
    @Synchronized fun bindExisting(c:Context,profiles:List<GameProfile>) {
        val store=c.getSharedPreferences(STORE,0)
        val missing=profiles.filter { !it.secondary && it.packageName.isNotBlank() && !store.contains(it.id.toString()) }
        if(missing.isEmpty()) return
        val editor=store.edit()
        missing.forEach { editor.putString(it.id.toString(),identity(it,Edition.of(c,it))) }
        check(editor.commit()) { "Could not preserve learning history" }
    }
    fun of(c:Context,game:GameProfile):String {
        val edition=Edition.of(c,game)
        if(game.secondary) return identity(game,edition)
        val origin=c.getSharedPreferences(STORE,0).getString(game.id.toString(),null)
        // The first assignment of a primary profile continues existing history.
        // bindExisting runs at startup and before later edits.
        return if(origin==null) "" else select(game,edition,origin)
    }
    fun of(c:Context,id:Int)=of(c,Profiles.all(c).single { it.id==id })
    fun key(c:Context,id:Int):String {
        val scope=of(c,id)
        return if(scope.isEmpty()) id.toString() else "$id@$scope"
    }
}
