package com.mute.micguard

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.animation.AnimationUtils
import android.widget.CheckBox
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var hogButton: AppCompatButton
    private lateinit var statusText: TextView
    private lateinit var hintText: TextView
    private lateinit var phoneCheck: CheckBox
    private lateinit var ring: View

    private val prefs by lazy { getSharedPreferences("micguard", MODE_PRIVATE) }

    private val stateListener: (Boolean) -> Unit = { running -> render(running) }

    private var pendingToggle = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.RECORD_AUDIO] == false) {
                pendingToggle = false
                render(false)
                return@registerForActivityResult
            }
            if (pendingToggle) {
                pendingToggle = false
                toggle()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        hogButton = findViewById(R.id.hogButton)
        statusText = findViewById(R.id.statusText)
        hintText = findViewById(R.id.hintText)
        phoneCheck = findViewById(R.id.phoneCheck)
        ring = findViewById(R.id.ring)

        phoneCheck.isChecked = prefs.getBoolean(MicHogService.KEY_ALLOW_PHONE, true)

        hogButton.setOnClickListener { ensurePermissionThenToggle() }

        phoneCheck.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(MicHogService.KEY_ALLOW_PHONE, checked).apply()
            if (StateBus.isRunning) MicHogService.updatePhoneOption(this, checked)
            updateHint(StateBus.isRunning)
        }

        askNotificationPermission()
    }

    override fun onStart() {
        super.onStart()
        StateBus.register(stateListener)
        StateBus.setRunning(prefs.getBoolean(MicHogService.KEY_ENABLED, false))
        render(StateBus.isRunning)
    }

    override fun onStop() {
        StateBus.unregister(stateListener)
        super.onStop()
    }

    private fun ensurePermissionThenToggle() {
        pendingToggle = true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                perms.add(Manifest.permission.READ_PHONE_STATE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            permissionLauncher.launch(perms.toTypedArray())
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.POST_NOTIFICATIONS,
                    Manifest.permission.RECORD_AUDIO
                )
            )
            return
        }
        pendingToggle = false
        toggle()
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingToggle = false
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    private fun toggle() {
        if (StateBus.isRunning) {
            MicHogService.stop(this)
            render(false)
        } else {
            MicHogService.start(this)
            render(true)
        }
    }

    private fun render(running: Boolean) {
        hogButton.text = getString(if (running) R.string.btn_release else R.string.btn_hog)
        hogButton.setBackgroundResource(
            if (running) R.drawable.bg_hog_button_active else R.drawable.bg_hog_button
        )
        statusText.text = getString(if (running) R.string.status_on else R.string.status_off)
        statusText.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.accent else R.color.text_dim)
        )
        ring.visibility = if (running) View.VISIBLE else View.GONE
        if (running) {
            ring.startAnimation(
                AnimationUtils.loadAnimation(this, R.anim.pulse)
            )
        } else {
            ring.clearAnimation()
        }
        updateHint(running)
    }

    private fun updateHint(running: Boolean) {
        hintText.text = getString(
            when {
                !running -> R.string.hint_idle
                phoneCheck.isChecked -> R.string.hint_on_phone_allowed
                else -> R.string.hint_on_phone_blocked
            }
        )
    }
}
