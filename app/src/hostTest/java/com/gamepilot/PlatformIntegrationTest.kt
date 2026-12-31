package com.gamepilot

import android.app.Application
import android.content.Intent
import android.app.AlertDialog
import android.os.Looper
import android.widget.EditText
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlertDialog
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
            assertTrue(root.findText("Mechanics and experiments").performClick())
            val lab=shadowOf(activity.get()).nextStartedActivity
            assertEquals(MechanicsActivity::class.java.name,lab.component?.className)
            assertEquals(26,lab.getIntExtra("editionId",-1))
            assertEquals("Global",lab.getStringExtra("editionServer"))
            assertTrue(root.findText("Gameplay").performClick())
            assertTrue(root.findText("Schedule and server resets").performClick())
            val opened=org.robolectric.Shadows.shadowOf(activity.get()).nextStartedActivity
            assertEquals(AdvancedSettingsActivity::class.java.name,opened.component?.className)
            assertEquals(26,opened.getIntExtra("edit_game_id",-1))
        } finally { activity.pause().stop().destroy() }
    }

    private fun View.waitForText(value:String):TextView {
        val deadline=System.nanoTime()+15_000_000_000L
        while(System.nanoTime()<deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            flatten().filterIsInstance<TextView>().firstOrNull {
                it.isShown && it.text.toString()==value
            }?.let { return it }
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L)
        }
        error("Missing $value. Found "+flatten().filterIsInstance<TextView>().map { it.text }.toList())
    }
    private fun dialog(vararg strings:String) {
        val dialog=ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        val fields=dialog.window!!.decorView.flatten().filterIsInstance<EditText>().toList()
        assertEquals(strings.size,fields.size)
        strings.forEachIndexed { index,text -> fields[index].setText(text) }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
    }

    @Test fun designRestoreCompareInspectAndReplayThroughControls() {
        val intent=Intent(context,MechanicsActivity::class.java).putExtra("editionId",913).putExtra("editionServer","NA")
        val activity=Robolectric.buildActivity(MechanicsActivity::class.java,intent).setup()
        try {
            var root=activity.get().window.decorView
            root.waitForText("New model").performClick()
            dialog("Plating")
            root.waitForText("Add input").performClick()
            dialog("density","4")
            root.waitForText("Add formula").performClick()
            dialog("total","density*1.25")
            activity.recreate()
            root=activity.get().window.decorView
            root.waitForText("Measure  ·  density").performClick()
            shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(1)
            root.waitForText("Measure  ·  total")
            root.waitForText("Validate and save").performClick()
            root.waitForText("Run experiment").performClick()
            root.waitForText("Vary an input").performClick()
            shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(0)
            dialog("8,12","3","19")
            root.waitForText("Simulation saved")
            root.waitForText("Mean difference   5")
            root.waitForText("Mean difference   10")
            root.waitForText("Inspect first trial").performClick()
            root.waitForText("End state")
            root.waitForText("‹  Results").performClick()
            root.waitForText("Return to models").performClick()
            root.waitForText("Saved experiments").performClick()
            root.waitForText("Plating").performClick()
            root.waitForText("Saved results reproduced")
        } finally { activity.pause().stop().destroy() }
    }
}
