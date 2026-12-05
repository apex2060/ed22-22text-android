package org.ed22.text22

import android.content.Intent
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
import android.text.format.DateUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.Executors
import org.ed22.text22.core.DaySync
import org.ed22.text22.core.Phone
import org.ed22.text22.core.Signing

class ThreadActivity : AppCompatActivity() {
    private lateinit var app: Ed22TextApp
    private lateinit var title: TextView
    private lateinit var recipients: EditText
    private lateinit var input: EditText
    private lateinit var preview: FrameLayout
    private lateinit var previewImage: ImageView
    private lateinit var simButton: MaterialButton
    private lateinit var list: RecyclerView

    private var threadId: Long = -1
    private var addresses: List<String> = emptyList()
    private var pendingImage: Pair<String, ByteArray>? = null
    private var subId = Sender.defaultSubId()
    private var subs: List<Pair<Int, String>> = emptyList()

    private val images = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val adapter by lazy { MessageAdapter() }
    private val observer = object : ContentObserver(main) { override fun onChange(selfChange: Boolean) = reload() }

    private val picker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { attach(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as Ed22TextApp
        setContentView(R.layout.activity_thread)
        applyInsets(findViewById(R.id.root))
        title = findViewById(R.id.title)
        recipients = findViewById(R.id.recipients)
        input = findViewById(R.id.input)
        preview = findViewById(R.id.preview)
        previewImage = findViewById(R.id.previewImage)
        simButton = findViewById(R.id.sim)
        list = findViewById(R.id.messages)
        list.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        list.adapter = adapter

        findViewById<ImageButton>(R.id.back).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.attach).setOnClickListener {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }
        findViewById<ImageButton>(R.id.removeAttachment).setOnClickListener { pendingImage = null; preview.visibility = View.GONE }
        findViewById<ImageButton>(R.id.send).setOnClickListener { send() }
        simButton.setOnClickListener { cycleSim() }

        handleIntent(intent)
        loadSubscriptions()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        threadId = intent.getLongExtra("threadId", -1)
        val data = intent.data
        if (threadId < 0 && data != null && data.scheme in setOf("sms", "smsto", "mms", "mmsto")) {
            val to = Uri.decode(data.schemeSpecificPart ?: "").substringBefore('?').split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
            if (to.isNotEmpty()) threadId = MessageStore.threadId(this, to)
            (intent.getStringExtra("sms_body") ?: intent.getStringExtra(Intent.EXTRA_TEXT))?.let { input.setText(it) }
        }
        if (intent.action == Intent.ACTION_SEND) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { input.setText(it) }
            @Suppress("DEPRECATION")
            (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else intent.getParcelableExtra(Intent.EXTRA_STREAM))
                ?.let { attach(it) }
        }
        recipients.visibility = if (threadId < 0) View.VISIBLE else View.GONE
        reload()
    }

    override fun onResume() {
        super.onResume()
        contentResolver.registerContentObserver(Uri.parse("content://mms-sms/"), true, observer)
        reload()
    }

    override fun onPause() {
        contentResolver.unregisterContentObserver(observer)
        super.onPause()
    }

    override fun onDestroy() { images.shutdownNow(); super.onDestroy() }

    private fun reload() {
        if (threadId < 0) { title.setText(R.string.new_message); adapter.submit(emptyList()); return }
        val id = threadId
        app.io.execute {
            val addrs = MessageStore.threadAddresses(this, id)
            val gone = app.hiddenIn(id)
            val msgs = MessageStore.messages(this, id).filter { DaySync.providerKey(it.uri.toString()) !in gone }
            MessageStore.markRead(this, id)
            Notifier.cancel(this, id)
            UnreadPush.push(this)
            val names = Contacts.names(this, addrs)
            runOnUiThread {
                addresses = addrs
                title.text = names.ifEmpty { getString(R.string.new_message) }
                adapter.group = addrs.size > 1
                adapter.submit(msgs)
                if (msgs.isNotEmpty()) list.scrollToPosition(msgs.size - 1)
            }
        }
    }

    private fun attach(uri: Uri) {
        app.io.execute {
            val mime = contentResolver.getType(uri) ?: "image/jpeg"
            val bytes = try { contentResolver.openInputStream(uri)?.use { it.readBytes() } } catch (e: Exception) { null } ?: return@execute
            val thumb = if (mime.startsWith("image/")) decodeSampled(bytes, 320) else null
            runOnUiThread {
                pendingImage = mime to bytes
                preview.visibility = View.VISIBLE
                if (thumb != null) previewImage.setImageBitmap(thumb) else previewImage.setImageResource(R.drawable.ic_video)
            }
        }
    }

    private fun send() {
        val text = input.text.toString().trim()
        val image = pendingImage
        if (text.isEmpty() && image == null) return
        val to = if (threadId >= 0) addresses else recipients.text.toString().split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        if (to.isEmpty()) { recipients.error = getString(R.string.need_recipient); return }
        input.setText(""); pendingImage = null; preview.visibility = View.GONE
        val sid = subId
        app.io.execute {
            val sent = if (image != null) Sender.sendMms(this, to, text.ifEmpty { null }, listOf(image), sid) else { Sender.sendText(this, to, text, sid); true }
            val newThread = MessageStore.threadId(this, to.map(Phone::normalize))
            runOnUiThread {
                if (!sent) MaterialAlertDialogBuilder(this).setTitle(R.string.send_blocked_title).setMessage(R.string.send_blocked_body)
                    .setPositiveButton(android.R.string.ok, null).show()
                if (threadId < 0) { threadId = newThread; recipients.visibility = View.GONE }
                reload()
            }
        }
    }

    /** Long-press: the child may delete a message from this screen only (it stays on the phone and in the parent's records). */
    private fun confirmDelete(m: MessageStore.Message) {
        MaterialAlertDialogBuilder(this).setTitle(R.string.delete_message_title).setMessage(R.string.delete_message_body)
            .setPositiveButton(R.string.delete_message) { _, _ ->
                val id = threadId
                DaySync.providerKey(m.uri.toString())?.let { key -> app.io.execute { app.hideMessage(id, key, m.uri.toString()); runOnUiThread { reload() } } }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun loadSubscriptions() {
        try {
            val sm = getSystemService(SubscriptionManager::class.java)
            subs = sm.activeSubscriptionInfoList.orEmpty().map { it.subscriptionId to (it.displayName?.toString() ?: "SIM ${it.simSlotIndex + 1}") }
        } catch (e: SecurityException) { subs = emptyList() }
        simButton.visibility = if (subs.size > 1) View.VISIBLE else View.GONE
        simButton.text = subs.firstOrNull { it.first == subId }?.second ?: subs.firstOrNull()?.second ?: ""
    }

    private fun cycleSim() {
        if (subs.size < 2) return
        val i = (subs.indexOfFirst { it.first == subId } + 1) % subs.size
        subId = subs[i].first; simButton.text = subs[i].second
    }

    private fun decodeSampled(data: ByteArray, target: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, o)
        var s = 1
        while (o.outWidth / (s * 2) >= target && o.outHeight / (s * 2) >= target) s *= 2
        return BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = s })
    }

    inner class MessageAdapter : RecyclerView.Adapter<MessageAdapter.VH>() {
        private var rows: List<MessageStore.Message> = emptyList()
        var group = false
        fun submit(r: List<MessageStore.Message>) { rows = r; notifyDataSetChanged() }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val row: LinearLayout = v as LinearLayout
            val bubble: LinearLayout = v.findViewById(R.id.bubble)
            val sender: TextView = v.findViewById(R.id.sender)
            val image: ImageView = v.findViewById(R.id.image)
            val hidden: TextView = v.findViewById(R.id.hidden)
            val body: TextView = v.findViewById(R.id.body)
            val meta: TextView = v.findViewById(R.id.meta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_message, parent, false))
        override fun getItemCount() = rows.size

        override fun onBindViewHolder(h: VH, i: Int) {
            val m = rows[i]
            h.row.gravity = if (m.outgoing) Gravity.END else Gravity.START
            h.bubble.setBackgroundResource(if (m.outgoing) R.drawable.bubble_out else R.drawable.bubble_in)
            h.sender.visibility = if (group && !m.outgoing && m.address != null) View.VISIBLE else View.GONE
            h.sender.text = m.address?.let { Contacts.name(this@ThreadActivity, it) }
            h.body.visibility = if (m.body.isNullOrEmpty()) View.GONE else View.VISIBLE
            h.body.text = m.body
            val ask = View.OnLongClickListener { confirmDelete(m); true }
            h.bubble.setOnLongClickListener(ask); h.body.setOnLongClickListener(ask)
            val time = DateUtils.formatDateTime(this@ThreadActivity, m.date, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL)
            h.meta.text = when (m.status) { "failed" -> getString(R.string.status_failed); "sending" -> getString(R.string.status_sending); else -> time }
            h.image.visibility = View.GONE; h.hidden.visibility = View.GONE
            h.image.setImageDrawable(null)
            val att = m.attachments.firstOrNull() ?: return
            h.itemView.tag = m.key
            images.execute {
                val bytes = MessageStore.readPart(this@ThreadActivity, att.partUri) ?: return@execute
                val hide = app.isHidden(Signing.sha256(bytes))
                val bmp = if (!hide && att.contentType.startsWith("image/")) decodeSampled(bytes, 720) else null
                main.post {
                    if (h.itemView.tag != m.key) return@post
                    when {
                        hide -> { h.hidden.visibility = View.VISIBLE; h.hidden.setText(R.string.picture_hidden) }
                        bmp != null -> { h.image.visibility = View.VISIBLE; h.image.setImageBitmap(bmp) }
                        else -> { h.hidden.visibility = View.VISIBLE; h.hidden.text = getString(R.string.attachment_label, att.contentType) }
                    }
                }
            }
        }
    }
}
