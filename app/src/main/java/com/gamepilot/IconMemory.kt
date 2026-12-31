package com.gamepilot

import android.graphics.Bitmap
import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A color/gradient descriptor of a single identified live control. No frame persistence. */
internal object IconMemory {
    private const val side=6
    data class Grid(val at:Long,val width:Int,val height:Int,val rgb:IntArray)
    @Volatile private var live:Grid?=null
    fun clear() { live=null }
    fun use(grid:Grid) { live=grid }
    fun capture(bitmap:Bitmap,time:Long):Grid {
        val w=min(bitmap.width,240)
        val h=(bitmap.height.toLong()*w/bitmap.width).toInt().coerceIn(1,768)
        val reduced=Bitmap.createScaledBitmap(bitmap,w,h,true)
        val colors=IntArray(w*h)
        reduced.getPixels(colors,0,w,0,0,w,h)
        if(reduced!==bitmap) reduced.recycle()
        return Grid(time,w,h,colors)
    }
    private fun descriptor(grid:Grid,cx:Int,cy:Int,w:Int,h:Int,vector:IntArray):Boolean {
        val left=cx-w/2
        val top=cy-h/2
        if(w<side || h<side || left<0 || top<0 || left+w>grid.width || top+h>grid.height) return false
        var energy=0
        var i=0
        for(y in 0 until side) for(x in 0 until side) {
            val pos=(top+(y*2+1)*h/(2*side))*grid.width+left+(x*2+1)*w/(2*side)
            val color=grid.rgb[pos]
            for(shift in 16 downTo 0 step 8) {
                val n=((color ushr shift) and 255)/8
                if(x>0) energy+=abs(n-vector[i-3])
                if(y>0) energy+=abs(n-vector[i-side*3])
                vector[i++]=n
            }
        }
        return energy>side*side*6
    }
    fun teach(frame:LiveFrame,rect:Rect):JSONObject? {
        val grid=live?.takeIf { it.at==frame.time }?:return null
        val w=(rect.width().toFloat()*grid.width/frame.width).roundToInt()
        val h=(rect.height().toFloat()*grid.height/frame.height).roundToInt()
        if(w>grid.width/3 || h>grid.height/3) return null
        val x=(rect.exactCenterX()*grid.width/frame.width).roundToInt()
        val y=(rect.exactCenterY()*grid.height/frame.height).roundToInt()
        val vector=IntArray(side*side*3)
        if(!descriptor(grid,x,y,w,h,vector)) return null
        return obj("w" to w,"h" to h,"gridHeight" to grid.height,"descriptor" to JSONArray(vector.toList()))
    }

    /** Require separated runner-up and repeated agreement. A template cannot grant an action. */
    fun locate(frame:LiveFrame,icon:JSONObject):Rect? {
        val grid=live?.takeIf { it.at==frame.time }?:return null
        val values=icon.getJSONArray("descriptor")
        if(values.length()!=side*side*3 || grid.height!=icon.getInt("gridHeight")) return null
        val reference=IntArray(values.length()) { values.getInt(it) }
        val scratch=IntArray(reference.size)
        val w=icon.getInt("w")
        val h=icon.getInt("h")
        if(w !in side..grid.width/3 || h !in side..grid.height/3) return null
        val candidates=mutableListOf<Triple<Int,Int,Int>>()
        for(y in h/2 until grid.height-h/2 step max(1,h/6)) {
            for(x in w/2 until grid.width-w/2 step max(1,w/6)) {
                if(!descriptor(grid,x,y,w,h,scratch)) continue
                var distance=0
                for(i in reference.indices) {
                    distance+=abs(reference[i]-scratch[i])
                    if(distance>3*reference.size) break
                }
                if(distance<=3*reference.size) candidates.add(Triple(distance,x,y))
            }
        }
        val best=candidates.minByOrNull { it.first }?:return null
        if(best.first>2*reference.size || candidates.any {
            (abs(it.second-best.second)>w/2 || abs(it.third-best.third)>h/2) && it.first<=best.first+reference.size
        }) return null
        return Rect((best.second-w/2)*frame.width/grid.width,(best.third-h/2)*frame.height/grid.height,
            (best.second+w/2)*frame.width/grid.width,(best.third+h/2)*frame.height/grid.height)
    }
}
