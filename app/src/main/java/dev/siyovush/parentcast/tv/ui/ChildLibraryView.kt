package dev.siyovush.parentcast.tv.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.*
import dev.siyovush.parentcast.tv.iptv.IptvCatalog
import dev.siyovush.parentcast.tv.iptv.LiveStreamSpec

internal data class ChildPlaylistCard(val id:String,val name:String,val ready:Int,val total:Int,val canStart:Boolean,val coverKey:String)
internal data class ChildChannelCard(val spec:LiveStreamSpec,val name:String,val language:String)

internal fun approvedChannelCards(catalog: IptvCatalog): List<ChildChannelCard> =
    catalog.childVisibleChannels.flatMap { channel ->
        channel.approvedStreams.map { stream ->
            ChildChannelCard(LiveStreamSpec(channel.key, stream.id, stream.url), channel.name, channel.language)
        }
    }

/** Only parent-selected programmes and exactly approved live streams are accepted here. */
internal class ChildLibraryView(context:Context,
    private val open:(String)->Unit,
    private val openChannel:(LiveStreamSpec)->Unit,
    private val loadCover:(String, (ByteArray?)->Unit)->Unit,
) : FrameLayout(context) {
    private val body=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(36),dp(24),dp(36),dp(24)) }
    private val grid=GridLayout(context).apply { columnCount=3 }
    private val message=TextView(context).apply { setTextColor(0xffb8cfc6.toInt());textSize=18f;setPadding(0,dp(12),0,dp(16)) }
    private val channelGrid=GridLayout(context).apply { columnCount=3;tag="iptvChannels" }
    private val channelMessage=TextView(context).apply { setTextColor(0xffb8cfc6.toInt());textSize=17f;setPadding(0,dp(8),0,dp(12));tag="iptvEmptyMessage" }
    private var renderKey:List<ChildPlaylistCard>?=null
    private var channelRenderKey:List<ChildChannelCard>?=null
    private var generation=0
    private val loaded=mutableSetOf<String>()
    init {
        setBackgroundColor(0xff101f1b.toInt())
        addView(ScrollView(context).apply { isFillViewport=true;addView(body) },LayoutParams(-1,-1))
        body.addView(TextView(context).apply { text="Что будем смотреть?";textSize=30f;setTextColor(Color.WHITE);typeface=android.graphics.Typeface.DEFAULT_BOLD })
        body.addView(message)
        body.addView(grid,LinearLayout.LayoutParams(-1,-2))
        body.addView(TextView(context).apply { text="Телевидение";textSize=26f;setTextColor(Color.WHITE);typeface=android.graphics.Typeface.DEFAULT_BOLD;setPadding(0,dp(24),0,0) })
        body.addView(channelMessage)
        body.addView(channelGrid,LinearLayout.LayoutParams(-1,-2))
        body.addView(TextView(context).apply { setText(dev.siyovush.parentcast.tv.R.string.child_channel_chooser_help);textSize=15f;setTextColor(0xffb8cfc6.toInt());setPadding(0,dp(20),0,0) })
    }
    fun render(cards:List<ChildPlaylistCard>) {
        if(cards==renderKey)return
        val focused=findFocus()?.tag as? String
        renderKey=cards;generation++;val version=generation;loaded.clear();grid.removeAllViews()
        message.text=if(cards.isEmpty())"Родитель ещё не выбрал программы для этого экрана." else "Только программы, выбранные родителем"
        cards.forEachIndexed { index,card ->
            val tile=LinearLayout(context).apply {
                orientation=LinearLayout.VERTICAL;isFocusable=true;isClickable=true;tag=card.id
                setPadding(dp(10),dp(10),dp(10),dp(14));background=tileBackground()
                contentDescription="${card.name}. Готово ${card.ready} из ${card.total}. ${if(card.canStart)"Смотреть" else "Ожидает подготовки"}"
            }
            val image=ImageView(context).apply { scaleType=ImageView.ScaleType.CENTER_CROP;setBackgroundColor(0xff29473b.toInt());contentDescription=null }
            tile.addView(image,LinearLayout.LayoutParams(-1,dp(130)))
            tile.addView(TextView(context).apply { text=card.name;textSize=20f;maxLines=2;setTextColor(Color.WHITE);setPadding(0,dp(10),0,dp(6)) })
            tile.addView(TextView(context).apply { text=if(card.canStart)"Смотреть · ${card.ready}/${card.total} готово" else "Ожидает подготовки · ${card.ready}/${card.total}";textSize=15f;setTextColor(0xffb8e8d4.toInt()) })
            fun requestImage() {
                if(!loaded.add(card.id))return
                loadCover(card.id) { bytes -> if(version==generation && bytes!=null) {
                    val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size)
                    if(bitmap!=null)image.setImageBitmap(bitmap)
                } }
            }
            tile.setOnFocusChangeListener { _,hasFocus -> if(hasFocus)requestImage() }
            tile.setOnClickListener { open(card.id) }
            grid.addView(tile,GridLayout.LayoutParams().apply {
                width=0;height=-2;columnSpec=GridLayout.spec(index%3,1f);rowSpec=GridLayout.spec(index/3)
                setMargins(dp(5),dp(5),dp(5),dp(5));setGravity(Gravity.FILL_HORIZONTAL)
            })
            if(index<3)requestImage()
        }
        if(visibility==View.VISIBLE)post {
            val programmeTarget=(cards.indexOfFirst { it.id==focused }.takeIf { it>=0 } ?: 0).let { grid.getChildAt(it) }
            (programmeTarget ?: channelGrid.getChildAt(0))?.requestFocus()
        }
    }
    fun renderChannels(cards:List<ChildChannelCard>) {
        if(cards==channelRenderKey)return
        channelRenderKey=cards;channelGrid.removeAllViews()
        channelMessage.text=if(cards.isEmpty()) {
            "Пока нет разрешённых каналов. Родитель может разрешить их в разделе «Телевидение»."
        } else {
            "Только каналы, разрешённые родителем"
        }
        cards.forEachIndexed { index,card ->
            val tile=LinearLayout(context).apply {
                orientation=LinearLayout.VERTICAL;isFocusable=true;isClickable=true;tag=card.spec.toString()
                setPadding(dp(12),dp(12),dp(12),dp(16));background=tileBackground()
                contentDescription="${card.name}. Прямой эфир. Язык ${card.language}."
                setOnClickListener { openChannel(card.spec) }
            }
            tile.addView(TextView(context).apply {
                text="ТВ";textSize=32f;gravity=Gravity.CENTER;setTextColor(0xffb8e8d4.toInt());setBackgroundColor(0xff29473b.toInt())
            },LinearLayout.LayoutParams(-1,dp(100)))
            tile.addView(TextView(context).apply { text=card.name;textSize=21f;maxLines=2;setTextColor(Color.WHITE);setPadding(0,dp(10),0,dp(6)) })
            tile.addView(TextView(context).apply { text=resources.getString(dev.siyovush.parentcast.tv.R.string.live_language,card.language);textSize=15f;setTextColor(0xffb8e8d4.toInt()) })
            channelGrid.addView(tile,GridLayout.LayoutParams().apply {
                width=0;height=-2;columnSpec=GridLayout.spec(index%3,1f);rowSpec=GridLayout.spec(index/3)
                setMargins(dp(5),dp(5),dp(5),dp(5));setGravity(Gravity.FILL_HORIZONTAL)
            })
        }
    }
    fun focusFirst() { post {
        if(findFocus()==null)(grid.getChildAt(0) ?: channelGrid.getChildAt(0))?.requestFocus()
    } }
    private fun tileBackground()=StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused),shape(0xff284d3e.toInt(),0xffa6e4c9.toInt(),4))
        addState(intArrayOf(android.R.attr.state_pressed),shape(0xff284d3e.toInt(),0xffa6e4c9.toInt(),4))
        addState(intArrayOf(),shape(0xff192f26.toInt(),0xff355347.toInt(),1))
    }
    private fun shape(fill:Int,line:Int,width:Int)=GradientDrawable().apply {setColor(fill);cornerRadius=dp(16).toFloat();setStroke(dp(width),line)}
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
}
