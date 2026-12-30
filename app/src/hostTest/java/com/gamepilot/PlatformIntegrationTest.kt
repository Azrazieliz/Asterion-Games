package com.gamepilot

import android.app.Application
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PlatformIntegrationTest: PlatformContract() {
    private fun View.flatten():Sequence<View> = sequence {
        yield(this@flatten)
        if(this@flatten is ViewGroup)
            for(i in 0 until childCount) yieldAll(getChildAt(i).flatten())
    }
    private fun View.findText(value:String):TextView =
        flatten().filterIsInstance<TextView>().first { it.text.toString()==value }

    @Test fun gameplayAndLaboratoryAreReachableFromTheSameWorkspace() {
        val intent=Intent(context,GamesWorkspace::class.java).putExtra("game",26).putExtra("page","Gameplay")
        val activity=Robolectric.buildActivity(GamesWorkspace::class.java,intent).setup()
        try {
            val root=activity.get().window.decorView
            assertTrue(root.findText("Create daily or farm objective").isEnabled)
            assertTrue(root.findText("Laboratory").performClick())
            assertTrue(root.findText("Build a team comparison").isEnabled)
            assertTrue(root.findText("Gameplay").performClick())
            assertTrue(root.findText("Schedule and server resets").performClick())
            val opened=org.robolectric.Shadows.shadowOf(activity.get()).nextStartedActivity
            assertEquals(AdvancedSettingsActivity::class.java.name,opened.component?.className)
            assertEquals(26,opened.getIntExtra("edit_game_id",-1))
        } finally { activity.pause().stop().destroy() }
    }
}
