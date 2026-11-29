package org.ed22.text22

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton

class ConversationListActivity : AppCompatActivity() {
    private lateinit var app: Ed22TextApp
    private lateinit var defaultCard: View
    private lateinit var empty: TextView
    private val adapter = ThreadAdapter { startActivity(Intent(this, ThreadActivity::class.java).putExtra("threadId", it.id)) }
    private val main = Handler(Looper.getMainLooper())
    private val observer = object : ContentObserver(main) { override fun onChange(selfChange: Boolean) = reload() }

    private val roleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { app.checkDefaultRole(); refreshDefault() }
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { reload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as Ed22TextApp
        setContentView(R.layout.activity_conversations)
        applyInsets(findViewById(R.id.root))
        defaultCard = findViewById(R.id.defaultCard)
        empty = findViewById(R.id.empty)
        findViewById<RecyclerView>(R.id.list).apply { layoutManager = LinearLayoutManager(this@ConversationListActivity); adapter = this@ConversationListActivity.adapter }
        findViewById<FloatingActionButton>(R.id.compose).setOnClickListener { startActivity(Intent(this, ThreadActivity::class.java)) }
        findViewById<View>(R.id.banner).setOnClickListener { showTransparency(this, app) }
        findViewById<Button>(R.id.makeDefault).setOnClickListener { requestDefault() }

        val perms = mutableListOf(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        permLauncher.launch(perms.toTypedArray())
    }

    override fun onResume() {
        super.onResume()
        contentResolver.registerContentObserver(Uri.parse("content://mms-sms/"), true, observer)
        refreshDefault()
        reload()
    }

    override fun onPause() {
        contentResolver.unregisterContentObserver(observer)
        super.onPause()
    }

    private fun refreshDefault() {
        app.checkDefaultRole()
        defaultCard.visibility = if (app.isDefaultSmsApp()) View.GONE else View.VISIBLE
    }

    private fun requestDefault() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_SMS)
        else Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
        roleLauncher.launch(intent)
    }

    private fun reload() {
        if (!app.isDefaultSmsApp() && checkSelfPermission(Manifest.permission.READ_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        app.io.execute {
            val rows = try { MessageStore.threads(this).map { it to Contacts.names(this, it.addresses) } } catch (e: Exception) { emptyList() }
            runOnUiThread {
                adapter.submit(rows)
                empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    class ThreadAdapter(private val onClick: (MessageStore.Thread) -> Unit) : RecyclerView.Adapter<ThreadAdapter.VH>() {
        private var rows: List<Pair<MessageStore.Thread, String>> = emptyList()
        fun submit(r: List<Pair<MessageStore.Thread, String>>) { rows = r; notifyDataSetChanged() }
        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.name); val snippet: TextView = v.findViewById(R.id.snippet); val time: TextView = v.findViewById(R.id.time)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_conversation, parent, false))
        override fun getItemCount() = rows.size
        override fun onBindViewHolder(h: VH, i: Int) {
            val (t, names) = rows[i]
            h.name.text = names.ifEmpty { h.itemView.context.getString(R.string.unknown_sender) }
            h.name.paint.isFakeBoldText = !t.read
            h.snippet.text = t.snippet.ifEmpty { h.itemView.context.getString(R.string.picture_message) }
            h.time.text = DateUtils.getRelativeTimeSpanString(t.date, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE)
            h.itemView.setOnClickListener { onClick(t) }
        }
    }
}

fun applyInsets(root: View) {
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
        v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
        WindowInsetsCompat.CONSUMED
    }
}

/** Plain-language notice of what 22Text records (shown from the banner). */
fun showTransparency(ctx: android.content.Context, app: Ed22TextApp) {
    val c = app.config
    val lines = mutableListOf(
        "Every text and picture message sent or received on this phone, including what it says, who it's with and when, is recorded and shared with Ed22.",
    )
    if (c.redactCodes) lines += "Sign-in and verification codes are removed before anything is shared."
    if (app.classifier != null) {
        lines += "Pictures and videos are checked on this phone. The pictures themselves are not uploaded; Ed22 only receives details about them."
        if (c.hideExplicitIncoming) lines += "Explicit pictures you receive are hidden."
        if (c.blockExplicitOutgoing) lines += "Explicit pictures can't be sent."
    }
    lines += "Records are kept for ${c.retentionDays} days and can't be erased from this phone."
    lines += "Texts to 911 and 988 are never blocked."
    MaterialAlertDialogBuilder(ctx)
        .setTitle(R.string.transparency_title)
        .setMessage(lines.joinToString("\n\n") { "• $it" })
        .setPositiveButton(android.R.string.ok, null)
        .show()
}
