package com.phonedeck.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private var dialog: AlertDialog? = null
    private val server by lazy { findViewById<EditText>(R.id.server) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        server.setText(getPreferences(MODE_PRIVATE).getString("server", ""))
        findViewById<Button>(R.id.control).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.start).setOnClickListener { begin() }
        findViewById<Button>(R.id.stop).setOnClickListener {
            stopService(Intent(this, ShareService::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        ShareService.listener = { render() }
        render()
    }

    override fun onPause() {
        ShareService.listener = null
        dialog?.dismiss()
        dialog = null
        super.onPause()
    }

    private fun render() {
        val control = if (ControlService.instance != null) "Control on" else "Control off"
        findViewById<TextView>(R.id.status).text = "${ShareService.status} · $control"
        findViewById<TextView>(R.id.code).text =
            ShareService.code?.chunked(4)?.let { it.take(2).joinToString("-") + "\n" + it.drop(2).joinToString("-") }
                ?: "— — — —"
        findViewById<Button>(R.id.start).isEnabled = !ShareService.running
        server.isEnabled = !ShareService.running

        if (ShareService.pending && dialog == null) {
            dialog = AlertDialog.Builder(this)
                .setTitle("Allow this connection?")
                .setMessage("A laptop entered your code. It will see your screen and, if control is on, operate your phone. Only allow if this is you.")
                .setCancelable(false)
                .setPositiveButton("Allow") { _, _ -> answer(ShareService.ALLOW) }
                .setNegativeButton("Deny") { _, _ -> answer(ShareService.DENY) }
                .create()
                .also {
                    it.show()
                    // Ignore taps while another app is drawn over the prompt.
                    it.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
                }
        } else if (!ShareService.pending) {
            dialog?.dismiss()
            dialog = null
        }
    }

    private fun answer(action: String) {
        dialog = null
        startService(Intent(this, ShareService::class.java).setAction(action))
    }

    private fun begin() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
            return
        }
        if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            return toast("Turn on notifications for PhoneDeck first")
        }
        if (normalisedUrl() == null) return toast("Use wss://your-site, or ws:// with a home Wi-Fi IP")
        val manager = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else manager.createScreenCaptureIntent()
        startActivityForResult(intent, 1)
    }

    /** wss:// anywhere; ws:// only to private (home network) IPv4 addresses. */
    private fun normalisedUrl(): String? {
        val text = server.text.toString().trim().trimEnd('/')
        val uri = Uri.parse(text)
        val host = uri.host ?: return null
        val private = Regex("""(10\.\d+|192\.168|172\.(1[6-9]|2\d|3[01]))\.\d+\.\d+""").matches(host)
        return if (uri.scheme == "wss" || (uri.scheme == "ws" && private)) "$text/ws" else null
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != 1 || resultCode != RESULT_OK || data == null) return
        val url = normalisedUrl() ?: return
        getPreferences(MODE_PRIVATE).edit().putString("server", server.text.toString().trim()).apply()
        startForegroundService(
            Intent(this, ShareService::class.java)
                .setAction(ShareService.START)
                .putExtra("url", url)
                .putExtra("projection", data)
        )
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
