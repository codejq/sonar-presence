package com.sonarpresence.recorder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Shared screen setup: language, edge-to-edge insets, permissions, small helpers. */
abstract class BaseActivity : Activity() {
    private var pendingAction: (() -> Unit)? = null
    private var langAtCreate = ""

    override fun attachBaseContext(newBase: Context) {
        langAtCreate = AppLocale.get(newBase)
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onResume() {
        super.onResume()
        // The language was changed on another screen: redraw this one in it.
        if (AppLocale.get(this) != langAtCreate) recreate()
    }

    /** Sets the layout and keeps it clear of the status bar, navigation bar, cutout and keyboard. */
    protected fun setScreen(layout: Int) {
        setContentView(layout)
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<View>(R.id.btnBack)?.setOnClickListener { finish() }
    }

    protected fun <T : View> view(id: Int): T = requireNotNull(findViewById<T>(id)) { "missing view $id" }

    protected fun toast(msg: CharSequence) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /** Runs [action] once the microphone (and on Android 13+ notification) permission is granted. */
    protected fun withPermissions(action: () -> Unit) {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isEmpty()) action() else {
            pendingAction = action
            requestPermissions(needed.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val action = pendingAction
        pendingAction = null
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action?.invoke()
        } else {
            AlertDialog.Builder(this)
                .setTitle(R.string.perm_title)
                .setMessage(R.string.perm_body)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }
}

/** Sets the text only when it differs, so a screen that refreshes often stays idle (and cheap) when nothing changes. */
fun android.widget.TextView.setTextIfChanged(s: CharSequence) {
    if (text?.toString() != s.toString()) text = s
}
