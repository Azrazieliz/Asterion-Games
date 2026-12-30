package com.gamepilot

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Per-game on-device experience graph. It preserves successful UI trajectories as
 * transitions, not as screenshots. Only paths with actual verified goal evidence
 * are eligible for autonomous replay without fresh text candidates.
 */
class ExperienceGraph(context: Context) : AutoCloseable {
    override fun close() = dbHelper.close()
    data class Edge(
        val actionKey: String,
        val label: String,
        val x: Float,
        val y: Float,
        val destination: String,
        val attempts: Int,
        val changes: Int,
        val verified: Int
    )
    private val dbHelper = object : SQLiteOpenHelper(context.applicationContext, "pilot_experience_v1.db", null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS trajectory (
                    game INTEGER NOT NULL,
                    namespace TEXT NOT NULL DEFAULT '',
                    goal TEXT NOT NULL,
                    scene TEXT NOT NULL,
                    action TEXT NOT NULL,
                    label TEXT NOT NULL,
                    x REAL NOT NULL,
                    y REAL NOT NULL,
                    destination TEXT NOT NULL,
                    attempts INTEGER NOT NULL,
                    changes INTEGER NOT NULL,
                    verified INTEGER NOT NULL,
                    updatedAt INTEGER NOT NULL,
                    PRIMARY KEY(game, namespace, goal, scene, action)
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX trajectory_to_v2 ON trajectory(game, namespace, goal, destination)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            check(oldVersion==1 && newVersion==2)
            // SQLiteOpenHelper wraps all DDL and the copy in one transaction.
            db.execSQL("ALTER TABLE trajectory RENAME TO trajectory_v1")
            onCreate(db)
            val columns="game,goal,scene,action,label,x,y,destination,attempts,changes,verified,updatedAt"
            db.execSQL("INSERT INTO trajectory ($columns) SELECT $columns FROM trajectory_v1")
            db.execSQL("DROP TABLE trajectory_v1")
        }
    }
    private fun row(db: SQLiteDatabase, game: Int, namespace:String, goal: String, scene: String, action: String): Edge? {
        db.query("trajectory",
            arrayOf("label", "x", "y", "destination", "attempts", "changes", "verified"),
            "game=? AND namespace=? AND goal=? AND scene=? AND action=?",
            arrayOf(game.toString(), namespace, goal, scene, action), null, null, null, "1"
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return Edge(action, cursor.getString(0), cursor.getFloat(1), cursor.getFloat(2),
                cursor.getString(3), cursor.getInt(4), cursor.getInt(5), cursor.getInt(6))
        }
    }
    @Synchronized fun observe(game: GameProfile, choice: Brain.Choice,
                               before: LiveFrame, after: LiveFrame, changed: Boolean) {
        val tap = choice.action as? GameAction.Tap ?: return
        try {
            val db = dbHelper.writableDatabase
            val namespace=LearningScope.of(dbHelperContext,game)
            val previous = row(db, game.id, namespace, choice.goal.id, before.sceneKey(), choice.key)
            val values = ContentValues().apply {
                put("game", game.id)
                put("namespace",namespace)
                put("goal", choice.goal.id)
                put("scene", before.sceneKey())
                put("action", choice.key)
                put("label", choice.label)
                put("x", tap.x)
                put("y", tap.y)
                put("destination", after.sceneKey())
                put("attempts", (previous?.attempts ?: 0) + 1)
                put("changes", (previous?.changes ?: 0) + if (changed) 1 else 0)
                put("verified", previous?.verified ?: 0)
                put("updatedAt", System.currentTimeMillis())
            }
            db.insertWithOnConflict("trajectory", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (error: Exception) {
            Events.record(dbHelperContext, "Trajectory write error: ${error.javaClass.simpleName}")
        }
    }
    private val dbHelperContext: Context = context.applicationContext
    @Synchronized fun verified(gameId: Int, goal: GameGoal, scene: String, action: String) {
        try {
            dbHelper.writableDatabase.execSQL(
                "UPDATE trajectory SET verified=verified+1 WHERE game=? AND namespace=? AND goal=? AND scene=? AND action=?",
                arrayOf(gameId.toString(), LearningScope.of(dbHelperContext,gameId), goal.id, scene, action)
            )
        } catch (error: Exception) {
            Events.record(dbHelperContext, "Trajectory verification error: ${error.javaClass.simpleName}")
        }
    }
    /**
     * Find a previously observed sequence toward actual game-result evidence.
     * Only game+goal-local trajectories are consulted. No image files are stored.
     */
    @Synchronized fun recommend(game: GameProfile, goal: GameGoal, scene: String): Edge? {
        return try {
            val db = dbHelper.readableDatabase
            val rows = mutableListOf<Pair<String, Edge>>()
            db.query("trajectory",
                arrayOf("scene", "action", "label", "x", "y", "destination",
                    "attempts", "changes", "verified"),
                "game=? AND namespace=? AND goal=?", arrayOf(game.id.toString(), LearningScope.of(dbHelperContext,game), goal.id),
                null, null, "updatedAt DESC", "25001"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val state = cursor.getString(0)
                    val edge = Edge(cursor.getString(1), cursor.getString(2),
                        cursor.getFloat(3), cursor.getFloat(4), cursor.getString(5),
                        cursor.getInt(6), cursor.getInt(7), cursor.getInt(8))
                    if (edge.x in 0f..1f && edge.y in 0f..1f)
                        rows.add(state to edge)
                }
            }
            val possible = rows.map { (state, e) ->
                RouteEdge(state, e.destination, e.actionKey, e.label,
                    e.attempts, e.changes, e.verified)
            }
            val best = RoutePlanner.ranked(scene, possible).firstOrNull { ranked ->
                !GameKnowledge.dangerous(ranked.edge.label)
            } ?: return null
            rows.firstOrNull { (state, e) ->
                state == scene && e.actionKey == best.edge.actionKey
            }?.second
        } catch (error: Exception) {
            Events.record(dbHelperContext, "Route lookup error: ${error.javaClass.simpleName}")
            null
        }
    }
    /** Export only learned state/action statistics. No screenshots or raw screen frames. */
    @Synchronized fun exportJson(): org.json.JSONArray {
        val all = org.json.JSONArray()
        val db = dbHelper.readableDatabase
        db.query("trajectory", null, null, null, null, null, "updatedAt DESC", "25001")
            .use { cursor ->
                val columns = arrayOf("game", "namespace", "goal", "scene", "action", "label",
                    "x", "y", "destination", "attempts", "changes", "verified", "updatedAt")
                while (cursor.moveToNext()) {
                    val row = org.json.JSONObject()
                    columns.forEach { column ->
                        val index = cursor.getColumnIndexOrThrow(column)
                        when (column) {
                            "game", "attempts", "changes", "verified" -> row.put(column, cursor.getInt(index))
                            "updatedAt" -> row.put(column, cursor.getLong(index))
                            "x", "y" -> row.put(column, cursor.getDouble(index))
                            else -> row.put(column, cursor.getString(index))
                        }
                    }
                    all.put(row)
                }
            }
        require(all.length()<=25000) { "More than 25,000 trajectories. A partial backup would lose data." }
        return all
    }
    @Synchronized fun importJson(records: org.json.JSONArray) {
        require(records.length() <= 25000) { "Too many trajectory records" }
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete("trajectory", null, null)
            for (i in 0 until records.length()) {
                val row = records.getJSONObject(i)
                val game = row.getInt("game")
                val x = row.getDouble("x")
                val y = row.getDouble("y")
                require(game in 1..1000000 && x in 0.0..1.0 && y in 0.0..1.0) {
                    "Invalid record at index $i"
                }
                val values = ContentValues().apply {
                    put("game", game)
                    put("namespace",row.optString("namespace",""))
                    put("goal", row.getString("goal"))
                    put("scene", row.getString("scene"))
                    put("action", row.getString("action"))
                    put("label", row.getString("label"))
                    put("x", x)
                    put("y", y)
                    put("destination", row.getString("destination"))
                    put("attempts", row.getInt("attempts"))
                    put("changes", row.getInt("changes"))
                    put("verified", row.getInt("verified"))
                    put("updatedAt", row.optLong("updatedAt", 0L))
                }
                db.insertOrThrow("trajectory", null, values)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

}
