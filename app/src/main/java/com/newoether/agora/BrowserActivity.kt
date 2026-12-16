package com.newoether.agora

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.newoether.agora.tool.BrowserController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * User takeover surface for the agent browser: shows the same persistent WebView the
 * browser tools drive, so the user can watch, log in, solve a captcha, or tap through
 * anything themselves, then hand control back to the model. Plain Views on purpose —
 * no Compose/navigation surgery in the main UI.
 */
class BrowserActivity : Activity() {

    private val scope = CoroutineScope(Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = BrowserController.currentTitle.ifBlank { "Agent Browser" }
            textSize = 14f
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun barButton(label: String, action: suspend () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { scope.launch { action() } }
        }
        bar.addView(barButton("‹") { BrowserController.back(this@BrowserActivity) })
        bar.addView(barButton("›") { BrowserController.forward(this@BrowserActivity) })
        bar.addView(barButton("⟳") { BrowserController.reload(this@BrowserActivity) })
        bar.addView(title)
        bar.addView(Button(this).apply {
            text = "Done"
            setOnClickListener { finish() }
        })
        root.addView(
            bar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val container = FrameLayout(this)
        root.addView(
            container,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        setContentView(root)

        scope.launch { BrowserController.attachTo(this@BrowserActivity, container) }
    }

    override fun onDestroy() {
        // Keep the page/session alive offscreen for the model's next tool call.
        scope.launch { BrowserController.detach() }
        super.onDestroy()
    }
}
