package com.newoether.agora

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.newoether.agora.tool.BrowserController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Live view of the agent browser, like a shared screen: the user watches the same
 * persistent WebView the browser tools drive (agent clicks/types show an in-page
 * cursor ripple, the status line says what it is doing), can take over with touch
 * and keyboard — which pauses the agent tools — then hand control back.
 * Plain Views on purpose — no Compose/navigation surgery in the main UI.
 */
class BrowserActivity : Activity() {

    private val scope = CoroutineScope(Dispatchers.Main)
    private var collectJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val urlField = EditText(this).apply {
            hint = "URL"
            textSize = 13f
            maxLines = 1
            setText(BrowserController.currentUrl)
            imeOptions = EditorInfo.IME_ACTION_GO
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    val target = text.toString()
                    if (target.isNotBlank()) scope.launch { BrowserController.open(this@BrowserActivity, target) }
                    true
                } else false
            }
        }
        fun barButton(label: String, action: suspend () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { scope.launch { action() } }
        }
        bar.addView(barButton("‹") { BrowserController.back(this@BrowserActivity) })
        bar.addView(barButton("›") { BrowserController.forward(this@BrowserActivity) })
        bar.addView(barButton("⟳") { BrowserController.reload(this@BrowserActivity) })
        bar.addView(urlField)
        bar.addView(Button(this).apply {
            text = "Vault"
            setOnClickListener {
                startActivity(Intent(this@BrowserActivity, VaultActivity::class.java))
            }
        })
        root.addView(
            bar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val statusLine = TextView(this).apply {
            textSize = 13f
            setPadding(24, 8, 24, 8)
            setBackgroundColor(Color.rgb(30, 41, 59))
            setTextColor(Color.WHITE)
        }
        root.addView(
            statusLine,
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

        // While the agent drives, a transparent shield eats touches so the user
        // watches without accidentally tapping the page. Take over removes it.
        val shield = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
        }

        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val takeoverButton = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                BrowserController.setUserControl(!BrowserController.userControl.value)
            }
        }
        controlBar.addView(takeoverButton)
        controlBar.addView(Button(this).apply {
            text = "Done"
            setOnClickListener { finish() }
        })
        root.addView(
            controlBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        setContentView(root)

        scope.launch {
            BrowserController.attachTo(this@BrowserActivity, container)
            container.addView(
                shield,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        collectJob = scope.launch {
            launch {
                BrowserController.status.collect { status ->
                    val who = if (BrowserController.userControl.value) "🧑 You" else "🤖 Agent"
                    statusLine.text = "$who · $status"
                }
            }
            launch {
                BrowserController.userControl.collect { userHasControl ->
                    shield.visibility = if (userHasControl) View.GONE else View.VISIBLE
                    takeoverButton.text = if (userHasControl) {
                        "Hand back to agent"
                    } else {
                        "Take over"
                    }
                    val who = if (userHasControl) "🧑 You" else "🤖 Agent"
                    statusLine.text = "$who · ${BrowserController.status.value}"
                }
            }
        }
    }

    override fun onDestroy() {
        collectJob?.cancel()
        // Handing the screen away must not leave the agent paused forever.
        if (BrowserController.userControl.value) BrowserController.setUserControl(false)
        // Keep the page/session alive offscreen for the model's next tool call.
        scope.launch { BrowserController.detach() }
        super.onDestroy()
    }
}
