package com.gamepilot

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Shared, resource-light phone layout for the editors and result inspectors.
 * A screen owns its worker. Navigation detaches results from the previous page. */
internal class StudioPage(val activity:Activity):Closeable {
    enum class Style { PRIMARY,SECONDARY,LINK,REMOVE }
    val ink=Color.rgb(237,242,250)
    val quiet=Color.rgb(172,189,211)
    val mint=Color.rgb(108,228,208)
    val coral=Color.rgb(255,157,150)
    val base=Color.rgb(11,17,29)
    val surface=Color.rgb(23,34,52)
    private val worker=Executors.newSingleThreadExecutor()
    private var active:Future<*>?=null
    private var generation=0L
    private var saving=false
    private var backAction:()->Unit={ activity.finish() }
    private val root=column()
    private val header=column()
    private val footer=column()
    private val status=column()
    private val scroll=ScrollView(activity)
    val body=column()
    private val options=LinearLayout.LayoutParams.MATCH_PARENT
    fun dp(n:Int)=(n*activity.resources.displayMetrics.density+0.5f).toInt()
    private fun column()=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
    private fun rounded(color:Int,radius:Int,border:Int?=null)=GradientDrawable().apply {
        cornerRadius=dp(radius).toFloat()
        setColor(color)
        if(border!=null) setStroke(dp(1),border)
    }

    init {
        root.fitsSystemWindows=true
        root.setBackgroundColor(base)
        val side=maxOf(dp(18),(activity.resources.displayMetrics.widthPixels-dp(690))/2)
        root.setPadding(side,dp(6),side,dp(8))
        root.addView(header)
        root.addView(status)
        scroll.addView(body,FrameLayout.LayoutParams(options,ViewGroup.LayoutParams.WRAP_CONTENT))
        scroll.isFillViewport=true
        body.setPadding(0,0,0,dp(30))
        root.addView(scroll,LinearLayout.LayoutParams(options,0,1f))
        root.addView(footer)
        activity.setContentView(root)
        if(Build.VERSION.SDK_INT>=33) activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,::back)
    }

    fun back() { if(saving) message("Saving changes…") else protect(backAction) }
    fun protect(block:()->Unit) {
        try { block() } catch(e:Exception) { message(e.message ?: "Check the selected values") }
    }
    fun message(text:String) { Toast.makeText(activity,text,Toast.LENGTH_LONG).show() }

    fun page(title:String,section:String,back:String,onBack:()->Unit) {
        cancel()
        body.removeAllViews()
        header.removeAllViews()
        footer.removeAllViews()
        scroll.scrollTo(0,0)
        backAction=onBack
        val nav=row(header)
        action("‹  $back",Style.LINK,nav) { back() }
        label(section,nav,12,quiet).apply {
            maxLines=2
            ellipsize=android.text.TextUtils.TruncateAt.END
            gravity=Gravity.END
            layoutParams=LinearLayout.LayoutParams(0,-2,1f)
        }
        label(title,body,27,ink,true).apply {
            isAccessibilityHeading=true
            setPadding(0,dp(4),0,dp(13))
        }
        body.alpha=.76f
        body.animate().alpha(1f).setDuration(150).start()
    }

    fun row(parent:LinearLayout=body)=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL
        gravity=Gravity.CENTER_VERTICAL
        parent.addView(this,LinearLayout.LayoutParams(-1,-2))
    }
    fun card(parent:LinearLayout=body)=column().apply {
        background=rounded(surface,18,Color.rgb(37,52,75))
        setPadding(dp(16),dp(13),dp(16),dp(13))
        parent.addView(this,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(12) })
    }
    fun label(value:String,parent:LinearLayout=body,size:Int=15,color:Int=quiet,bold:Boolean=false)=TextView(activity).apply {
        text=value
        textSize=size.toFloat()
        setTextColor(color)
        if(bold) typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
        setLineSpacing(0f,1.1f)
        setPadding(0,dp(4),0,dp(4))
        parent.addView(this)
    }
    fun heading(value:String,parent:LinearLayout=body)=label(value,parent,18,ink,true).apply {
        isAccessibilityHeading=true
        if(parent===body) setPadding(0,dp(12),0,dp(10))
    }
    fun action(title:String,style:Style=Style.SECONDARY,parent:LinearLayout=body,click:()->Unit):Button {
        val fg=when(style) { Style.PRIMARY -> base; Style.REMOVE -> coral; Style.LINK -> mint; else -> ink }
        val fill=when(style) { Style.PRIMARY -> mint; Style.SECONDARY -> Color.rgb(37,53,78); else -> Color.TRANSPARENT }
        return Button(activity).apply {
            isAllCaps=false
            text=title
            textSize=15f
            minHeight=dp(48)
            minimumHeight=dp(48)
            minWidth=0
            setTextColor(fg)
            stateListAnimator=null
            setPadding(dp(if(style==Style.LINK) 6 else 13),dp(10),dp(13),dp(10))
            background=RippleDrawable(ColorStateList.valueOf(Color.argb(45,235,255,255)),
                rounded(fill,13),rounded(Color.WHITE,13))
            if(style==Style.LINK) gravity=Gravity.START or Gravity.CENTER_VERTICAL
            val wide=parent.orientation==LinearLayout.VERTICAL
            parent.addView(this,LinearLayout.LayoutParams(if(wide) -1 else -2,-2).apply {
                topMargin=dp(3)
                bottomMargin=dp(4)
                if(!wide) marginEnd=dp(6)
            })
            setOnClickListener {
                if(saving) message("Saving changes…") else protect(click)
            }
        }
    }
    fun primary(title:String,click:()->Unit) { action(title,Style.PRIMARY,footer,click) }

    fun choose(title:String,items:List<String>,onSelect:(Int)->Unit) {
        require(items.isNotEmpty()) { "No available choices" }
        AlertDialog.Builder(activity).setTitle(title).setItems(items.toTypedArray()) { _,i ->
            protect { onSelect(i) }
        }.setNegativeButton("Cancel",null).show()
    }

    fun confirm(title:String,detail:String,verb:String,click:()->Unit) {
        AlertDialog.Builder(activity).setTitle(title).setMessage(detail).setPositiveButton(verb) { _,_ -> protect(click) }
            .setNegativeButton("Cancel",null).show()
    }

    inner class Sheet(private val title:String) {
        private val form=column().apply { setPadding(dp(22),dp(8),dp(22),dp(10)) }
        fun info(value:String) { label(value,form,14) }
        fun text(name:String,value:String="",hint:String="",max:Int=4096,lines:Int=1,
                 type:Int=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS):()->String {
            val caption=label(name,form,14,mint,true)
            val field=EditText(activity).apply {
                id=View.generateViewId()
                caption.labelFor=id
                inputType=type or if(lines>1) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
                isSingleLine=lines==1
                minLines=lines
                minHeight=dp(48)
                setTextColor(ink)
                setHintTextColor(quiet)
                this.hint=hint
                setText(value)
                filters=arrayOf(InputFilter.LengthFilter(max))
                importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                form.addView(this)
            }
            return { field.text.toString().trim() }
        }
        fun select(name:String,choices:List<String>,selected:String?=null):()->String {
            require(choices.isNotEmpty()) { "Create at least one $name first" }
            val caption=label(name,form,14,mint,true)
            val field=Spinner(activity).apply {
                id=View.generateViewId()
                caption.labelFor=id
                minimumHeight=dp(48)
                adapter=ArrayAdapter(activity,android.R.layout.simple_spinner_dropdown_item,choices)
                setSelection(choices.indexOf(selected).coerceAtLeast(0))
                form.addView(this)
            }
            return { choices[field.selectedItemPosition] }
        }
        fun show(verb:String="Apply",commit:()->Unit) {
            val problem=label("",form,14,coral).apply { visibility=View.GONE }
            val dialog=AlertDialog.Builder(activity).setTitle(title).setView(ScrollView(activity).apply { addView(form) })
                .setPositiveButton(verb,null).setNegativeButton("Cancel",null).create()
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try { commit(); dialog.dismiss() }
                catch(e:Exception) {
                    problem.visibility=View.VISIBLE
                    problem.text=e.message ?: "Check your entry"
                    problem.post { problem.requestRectangleOnScreen(android.graphics.Rect(0,0,problem.width,problem.height)) }
                }
            }
        }
    }

    fun cancel() {
        generation++
        active?.cancel(true)
        active=null
        saving=false
        status.removeAllViews()
        footer.visibility=View.VISIBLE
    }

    fun <T> work(description:String,cancellable:Boolean=true,task:((Int,Int)->Unit)->T,done:(T)->Unit) {
        if(active!=null) { message("Wait for the current operation to finish"); return }
        saving=!cancellable
        val request=++generation
        status.removeAllViews()
        footer.visibility=View.GONE
        val line=row(status)
        val title=label(description,line,14,mint).apply { layoutParams=LinearLayout.LayoutParams(0,-2,1f) }
        if(cancellable) action("Stop",Style.LINK,line,::cancel)
        val bar=ProgressBar(activity,null,android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate=true
            status.addView(this)
        }
        active=worker.submit {
            var last=0L
            val result=runCatching {
                task { completed,total ->
                    val now=android.os.SystemClock.uptimeMillis()
                    if(now-last>150 || completed==total) {
                        last=now
                        activity.runOnUiThread {
                            if(request==generation) {
                                title.text="$description  ·  $completed / $total"
                                bar.isIndeterminate=false
                                bar.max=total
                                bar.progress=completed
                            }
                        }
                    }
                }
            }
            activity.runOnUiThread {
                if(request!=generation || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                active=null
                saving=false
                footer.visibility=View.VISIBLE
                status.removeAllViews()
                result.onSuccess { protect { done(it) } }.onFailure { error ->
                    label(error.message ?: "Operation failed. Check the source and retry.",status,14,coral)
                    action("Dismiss",Style.LINK,status) { status.removeAllViews() }
                }
            }
        }
    }

    override fun close() { cancel(); worker.shutdownNow() }
}
