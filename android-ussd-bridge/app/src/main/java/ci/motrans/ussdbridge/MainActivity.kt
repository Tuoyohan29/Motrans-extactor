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
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import ci.motrans.ussdbridge.agent.Agent
import ci.motrans.ussdbridge.databinding.ActivityMainBinding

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
        binding.reglageEntete.setOnClickListener { setReglageOuvert(binding.reglageCorps.visibility != View.VISIBLE) }
        setReglageOuvert(!(Agent.store.configured && (!Variant.needsPin || Agent.store.hasPin())))
        if (!Variant.needsPin) { binding.pinLayout.visibility = View.GONE; binding.pinState.visibility = View.GONE }
        if (!Variant.usesNotifications) binding.btnNotif.visibility = View.GONE
        binding.btnToggle.setOnClickListener {
            if (isOn()) {
                Agent.store.stopped = true
                BridgeForegroundService.stop(this)
            } else {
                save()
                ensurePermissions()
                Agent.store.stopped = false
                BridgeForegroundService.start(this)
            }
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
        binding.editToken.text?.clear()
        binding.editPin.text?.clear()
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
        if (store.configured && (!Variant.needsPin || store.hasPin())) setReglageOuvert(false)
        refresh()
    }

    private fun isOn() = BridgeForegroundService.running && !Agent.store.stopped

    private fun setReglageOuvert(ouvert: Boolean) {
        binding.reglageCorps.visibility = if (ouvert) View.VISIBLE else View.GONE
    }

    private fun refresh() {
        val etat = UiState.etat()
        val (couleur, titre) = when (etat) {
            Etat.ON -> R.color.vert to R.string.etat_on
            Etat.OFF -> R.color.gris_voyant to R.string.etat_off
            Etat.BAD -> R.color.piment to R.string.etat_bad
        }
        binding.voyant.background.mutate().setTint(ContextCompat.getColor(this, couleur))
        binding.etatTitre.setText(titre)
        binding.etatTitre.setTextColor(ContextCompat.getColor(this, if (etat == Etat.BAD) R.color.piment else R.color.papier))
        binding.etatDetail.setText(
            when {
                !Agent.store.configured -> R.string.detail_setup
                etat == Etat.OFF -> R.string.detail_off
                etat == Etat.BAD && !Variant.accessibilityEnabled() -> R.string.detail_a11y
                etat == Etat.BAD -> R.string.detail_offline
                else -> R.string.detail_ok
            },
        )
        binding.valBeat.text = if (Agent.lastHeartbeatOk == 0L) getString(R.string.beat_none)
        else getString(R.string.beat_ago, (System.currentTimeMillis() - Agent.lastHeartbeatOk) / 1000)
        binding.valQueue.text = Agent.outbox.size.toString()
        binding.valOp.text = Agent.currentOperation ?: getString(R.string.op_none)

        val reglageOk = Agent.store.configured && (!Variant.needsPin || Agent.store.hasPin())
        binding.reglageEtat.setText(if (reglageOk) R.string.reglage_ok else R.string.reglage_todo)
        binding.pinState.setText(if (Agent.store.hasPin()) R.string.pin_saved else R.string.pin_missing)

        val on = isOn()
        binding.btnToggle.setText(if (on) R.string.btn_halt else R.string.btn_go)
        binding.btnToggle.setBackgroundColor(ContextCompat.getColor(this, if (on) R.color.noir else R.color.vert))
        binding.btnToggle.setTextColor(ContextCompat.getColor(this, if (on) R.color.papier else R.color.noir))
        binding.btnAccessibility.setText(if (Variant.accessibilityEnabled()) R.string.a11y_btn_ok else R.string.a11y_btn_todo)
        val notifOk = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        binding.btnNotif.setText(if (notifOk) R.string.notif_btn_ok else R.string.notif_btn_todo)
    }

    private fun ensurePermissions() {
        val needed = Variant.runtimePermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
    }
}
