package com.gamepilot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Geometry and small aggregate descriptors only. No raw image survives in a
 * scene. A shape is evidence about layout, never authorization to interact. */
class VisualStructure internal constructor(
    val width:Int,val height:Int,val regions:List<Region>,val meters:List<Meter>,
    val groups:List<Group>,val contrasts:IntArray,val luma:Int
) {
    enum class Kind { PANEL, TILE, STRIP, CONTROL, OBJECT }
    data class Region(val left:Int,val top:Int,val right:Int,val bottom:Int,
                      val rgb:Int,val density:Int,val kind:Kind) {
        val width get()=right-left
        val height get()=bottom-top
        val area get()=width*height
        val x get()=(left+right)/2
        val y get()=(top+bottom)/2
        fun contains(px:Int,py:Int)=px in left until right && py in top until bottom
    }
    data class Meter(val start:Region,val end:Region,val fraction:Double)
    data class Group(val members:List<Int>,val columns:Int,val rows:Int)
    fun at(x:Double,y:Double):Region? {
        val px=(x*width).toInt()
        val py=(y*height).toInt()
        return regions.filter { it.contains(px,py) }.minByOrNull { it.area }
    }
    fun difference(other:VisualStructure):Double {
        if(width.toDouble()*other.height/(height*other.width) !in .96..1.04) return 1.0
        return contrasts.indices.sumOf { min(64,abs(contrasts[it]-other.contrasts[it])) }/(64.0*contrasts.size)
    }

    /** Aggregate evidence of a blocking sheet. Only infer occlusion when an
     * independent darkening cue and a new central panel are both present. */
    fun modalSince(old:VisualStructure):Region? {
        if(old.luma-luma<25 || width!=old.width || height!=old.height) return null
        return regions.filter { panel ->
            panel.kind==Kind.PANEL && panel.contains(width/2,height/2) && panel.left>1 && panel.top>1 &&
                panel.right<width-1 && panel.bottom<height-1 && old.regions.none {
                    it.kind==Kind.PANEL && abs(it.left-panel.left)+abs(it.right-panel.right)+
                        abs(it.top-panel.top)+abs(it.bottom-panel.bottom)<10
                }
        }.maxByOrNull { it.area }
    }
}

internal object LayoutAnalysis {
    private fun rgbDistance(a:Int,b:Int)=maxOf(abs((a and 255)-(b and 255)),
        abs(((a shr 8) and 255)-((b shr 8) and 255)),abs(((a shr 16) and 255)-((b shr 16) and 255)))
    private fun light(c:Int)=(((c shr 16) and 255)+2*((c shr 8) and 255)+(c and 255))/4

    /** Adaptive image-space connected components on an already reduced image.
     * Both neighbor distance and distance to the seed constrain gradual ramps. */
    fun extract(width:Int,height:Int,pixels:IntArray):VisualStructure {
        require(width in 1..2048 && height in 1..2048 && width*height==pixels.size && pixels.size<=250_000)
        val used=BooleanArray(pixels.size)
        val queue=IntArray(pixels.size)
        val parts=mutableListOf<VisualStructure.Region>()
        var luma=0
        val tiles=IntArray(12*8)
        val weight=IntArray(tiles.size)
        var noise=0L
        for(i in pixels.indices) {
            val value=light(pixels[i])
            val bin=((i/width)*8/height)*12+(i%width)*12/width
            tiles[bin]+=value
            weight[bin]++
            luma+=value
            if(i%width>0) noise+=min(rgbDistance(pixels[i],pixels[i-1]),40)
        }
        val tolerance=12+min(18,(noise*2/pixels.size).toInt())
        for(seed in pixels.indices) {
            if(used[seed]) continue
            if(seed%4096==0 && Thread.currentThread().isInterrupted) throw InterruptedException()
            used[seed]=true
            queue[0]=seed
            var head=0
            var tail=1
            var x0=width; var x1=0
            var y0=height; var y1=0
            var red=0; var green=0; var blue=0
            while(head<tail) {
                val k=queue[head++]
                val x=k%width; val y=k/width
                val color=pixels[k]
                red+=(color shr 16) and 255
                green+=(color shr 8) and 255
                blue+=color and 255
                x0=min(x0,x); x1=max(x1,x+1)
                y0=min(y0,y); y1=max(y1,y+1)
                for(d in 0..3) {
                    val adjacent=when(d) {
                        0 -> if(x>0) k-1 else continue
                        1 -> if(x+1<width) k+1 else continue
                        2 -> if(y>0) k-width else continue
                        else -> if(y+1<height) k+width else continue
                    }
                    if(!used[adjacent] && rgbDistance(color,pixels[adjacent])<=tolerance &&
                        rgbDistance(pixels[seed],pixels[adjacent])<=tolerance*3) {
                        used[adjacent]=true
                        queue[tail++]=adjacent
                    }
                }
            }
            val w=x1-x0; val h=y1-y0
            val area=w*h
            if(w<3 || h<2 || tail<max(12,pixels.size/4800) || area>pixels.size*.9 || tail*4<area) continue
            val density=100*tail/area
            val aspect=w.toDouble()/h
            val kind=when {
                area>pixels.size*.10 && density>=45 -> VisualStructure.Kind.PANEL
                density>=65 && (aspect>=5 || aspect<=.20) -> VisualStructure.Kind.STRIP
                density>=48 && aspect in .68..1.45 -> VisualStructure.Kind.TILE
                density>=53 && aspect in 1.45..5.0 -> VisualStructure.Kind.CONTROL
                else -> VisualStructure.Kind.OBJECT
            }
            val mean=(red/tail shl 16) or (green/tail shl 8) or (blue/tail)
            parts.add(VisualStructure.Region(x0,y0,x1,y1,mean,density,kind))
        }
        val regions=parts.sortedByDescending { it.area }.take(160)
        val meters=mutableListOf<VisualStructure.Meter>()
        val assigned=mutableSetOf<Int>()
        val groups=mutableListOf<VisualStructure.Group>()
        for((i,first) in regions.withIndex()) {
            if(first.kind==VisualStructure.Kind.PANEL) continue
            if(first.density>=75) for(second in regions) {
                if(second===first || second.density<75 || rgbDistance(first.rgb,second.rgb)<35) continue
                val horizontal=abs(first.right-second.left)<=1 && abs(first.top-second.top)<=1 &&
                    abs(first.bottom-second.bottom)<=1 && first.width+second.width>6*max(first.height,second.height)
                val vertical=abs(first.top-second.bottom)<=1 && abs(first.left-second.left)<=1 &&
                    abs(first.right-second.right)<=1 && first.height+second.height>6*max(first.width,second.width)
                if(!horizontal && !vertical) continue
                val fraction=if(horizontal) first.width.toDouble()/(first.width+second.width)
                    else first.height.toDouble()/(first.height+second.height)
                meters.add(VisualStructure.Meter(first,second,fraction))
            }
            if(i in assigned || first.height<5 || first.width<5) continue
            val peers=regions.indices.filter { j ->
                val candidate=regions[j]
                j !in assigned && abs(candidate.width-first.width)<=max(1,first.width/7) &&
                    abs(candidate.height-first.height)<=max(1,first.height/7)
            }
            if(peers.size<3) continue
            fun bands(axis:(VisualStructure.Region)->Int,tolerance:Int):Int {
                var prev=-tolerance-1
                var count=0
                peers.map { axis(regions[it]) }.sorted().forEach { x ->
                    if(x-prev>tolerance) { prev=x; count++ }
                }
                return count
            }
            val cols=bands({ it.x },first.width/3)
            val rows=bands({ it.y },first.height/3)
            if(cols*rows<peers.size || cols*rows>peers.size*1.5) continue
            val sorted=peers.sortedWith(compareBy<Int> { regions[it].y }.thenBy { regions[it].x })
            groups.add(VisualStructure.Group(sorted,cols,rows))
            assigned.addAll(peers)
        }
        val mean=luma/pixels.size
        return VisualStructure(width,height,regions,meters,groups,
            IntArray(tiles.size) { if(weight[it]==0) 0 else tiles[it]/weight[it]-mean },mean)
    }
}
