package com.newoether.agora

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.newoether.agora.tool.CredentialVault

/**
 * Credential vault manager. Passwords are write-only here: once saved they are
 * never displayed again (only site + username, password masked). The agent can
 * fill a saved login into its own site via browser_fill_login but can never read
 * the values. Storage is AES-GCM with an Android Keystore key.
 */
class VaultActivity : Activity() {

    private lateinit var listContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        root.addView(TextView(this).apply {
            text = "Credential Vault"
            textSize = 20f
        })
        root.addView(TextView(this).apply {
            text = "Saved logins are encrypted on this phone. The agent can fill " +
                "them into their own site, but can never see the password. " +
                "Passwords are never shown after saving."
            textSize = 13f
            setPadding(0, 16, 0, 32)
        })

        val siteField = EditText(this).apply {
            hint = "Site (e.g. github.com)"
            maxLines = 1
        }
        val usernameField = EditText(this).apply {
            hint = "Username / email"
            maxLines = 1
        }
        val passwordField = EditText(this).apply {
            hint = "Password"
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(siteField)
        root.addView(usernameField)
        root.addView(passwordField)
        root.addView(Button(this).apply {
            text = "Save login"
            setOnClickListener {
                val ok = CredentialVault.add(
                    this@VaultActivity,
                    siteField.text.toString(),
                    usernameField.text.toString().trim(),
                    passwordField.text.toString(),
                )
                if (ok) {
                    siteField.text.clear()
                    usernameField.text.clear()
                    passwordField.text.clear()
                    Toast.makeText(this@VaultActivity, "Saved to vault", Toast.LENGTH_SHORT).show()
                    refreshList()
                } else {
                    Toast.makeText(
                        this@VaultActivity,
                        "Fill site, username and password",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        })

        root.addView(TextView(this).apply {
            text = "Saved logins"
            textSize = 16f
            setPadding(0, 48, 0, 16)
        })
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listContainer)
        root.addView(Button(this).apply {
            text = "Done"
            setOnClickListener { finish() }
        })

        setContentView(ScrollView(this).apply { addView(root) })
        refreshList()
    }

    private fun refreshList() {
        listContainer.removeAllViews()
        val entries = CredentialVault.list(this)
        if (entries.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = "No logins saved yet."
                textSize = 13f
            })
            return
        }
        entries.forEach { entry ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(this).apply {
                text = "${entry.site}\n${entry.username} · ••••••••"
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(Button(this).apply {
                text = "Delete"
                setOnClickListener {
                    CredentialVault.delete(this@VaultActivity, entry.site, entry.username)
                    refreshList()
                }
            })
            listContainer.addView(row)
        }
    }
}
