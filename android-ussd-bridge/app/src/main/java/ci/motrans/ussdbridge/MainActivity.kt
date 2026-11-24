package ci.motrans.ussdbridge

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import ci.motrans.ussdbridge.agent.Agent
import ci.motrans.ussdbridge.databinding.ActivityMainBinding
import ci.motrans.ussdbridge.ussd.UssdController

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Agent.init(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Le jeton et le PIN ne sont jamais reaffiches : champs vides, etat en clair.
        binding.editUrl.setText(Agent.store.serverUrl)
        binding.editId.setText(Agent.store.extractorId)

        binding.btnSave.setOnClickListener { save() }
        binding.btnStart.setOnClickListener {
            save()
            ensurePermissions()
            Agent.store.stopped = false
            BridgeForegroundService.start(this)
            refresh()
        }
        binding.btnStop.setOnClickListener {
            Agent.store.stopped = true
            BridgeForegroundService.stop(this)
            refresh()
        }
        binding.btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.btnNotif.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        binding.btnBattery.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
            )
        }
        ensurePermissions()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun save() {
        val store = Agent.store
        store.serverUrl = binding.editUrl.text.toString()
        store.extractorId = binding.editId.text.toString()
        val token = binding.editToken.text.toString()
        if (token.isNotBlank()) store.token = token
        val pin = binding.editPin.text.toString()
        if (pin.isNotBlank()) store.setPin(pin)
        binding.editToken.text.clear()
        binding.editPin.text.clear()
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
        refresh()
    }

    private fun refresh() {
        val a11y = if (UssdController.accessibilityEnabled) R.string.a11y_on else R.string.a11y_off
        val beat = if (Agent.lastHeartbeatOk == 0L) "-" else "${(System.currentTimeMillis() - Agent.lastHeartbeatOk) / 1000} s"
        binding.status.text = getString(R.string.status_full, Agent.summary(), getString(a11y), beat, Agent.outbox.size)
        binding.pinState.setText(if (Agent.store.hasPin()) R.string.pin_saved else R.string.pin_missing)
    }

    private fun ensurePermissions() {
        val needed = mutableListOf(
            Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE, Manifest.permission.RECEIVE_SMS,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
    }
}
