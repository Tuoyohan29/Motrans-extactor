package ci.motrans.ussdbridge.wave

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect as AndroidRect
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Service d'accessibilite LIMITE a com.wave.business (voir accessibility_service_config.xml).
 * Il est le "telephone" du lecteur : lit l'ecran, appuie sur une entree d'historique, touche retour,
 * glisse vers le bas. Aucune saisie de texte, aucune autre action. Dernier garde-fou : tout appui
 * est re-verifie ici contre les boutons interdits (Rembourser, Partager, boutons d'argent).
 */
class WaveAccessibilityService : AccessibilityService(), WavePhone {
    @Volatile private var lastClass: String? = null

    override fun onServiceConnected() { instance = this }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (event.packageName?.toString() != WaveScreens.PACKAGE) return
        val cls = event.className?.toString() ?: return
        if (cls.endsWith("Activity")) lastClass = cls.substringAfterLast('.')
    }

    // --- WavePhone -------------------------------------------------------------------
    override fun root(): UiNode? = rootInActiveWindow?.let { toNode(it) }

    override fun foreground(): Pair<String?, String?> {
        val raw = rootInActiveWindow ?: return null to null
        val pkg = raw.packageName?.toString()
        if (pkg != WaveScreens.PACKAGE) return pkg to null
        // Le contenu fait foi pour accueil / detail ; sinon dernier ecran annonce par le systeme.
        val cls = when (WaveScreens.kind(toNode(raw))) {
            "home" -> WaveScreens.HOME
            "receipt" -> WaveScreens.RECEIPT
            else -> lastClass
        }
        return pkg to cls
    }

    override fun tap(x: Int, y: Int) {
        val r = root() ?: throw Unexpected("ecran_inattendu", "appui annule : ecran illisible")
        if (!WaveScreens.safePoint(r, x, y)) throw Unexpected("appui_interdit", "appui annule : bouton interdit")
        gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 60)
    }

    override fun swipeDown() {
        val m = resources.displayMetrics
        val path = Path().apply {
            moveTo(m.widthPixels / 2f, m.heightPixels * 0.30f)
            lineTo(m.widthPixels / 2f, m.heightPixels * 0.65f)
        }
        gesture(path, 400)
    }

    override fun back() { performGlobalAction(GLOBAL_ACTION_BACK) }

    override fun launch(pkg: String) {
        packageManager.getLaunchIntentForPackage(pkg)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(it)
        }
    }

    override fun awake(): Boolean = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive

    @Suppress("DEPRECATION")
    override fun wake() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "motrans:wave-wake")
            .acquire(3_000)
    }

    override fun locked(): Boolean = (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    override fun sleep(sec: Double) { Thread.sleep((sec * 1000).toLong()) }

    private fun gesture(path: Path, durationMs: Long) {
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        val done = CountDownLatch(1)
        var ok = false
        val accepted = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { ok = true; done.countDown() }
            override fun onCancelled(d: GestureDescription?) { done.countDown() }
        }, null)
        if (!accepted || !done.await(3, TimeUnit.SECONDS) || !ok) throw Unexpected("geste_refuse", "le geste n'a pas ete execute")
    }

    private fun toNode(n: AccessibilityNodeInfo): UiNode {
        val r = AndroidRect()
        n.getBoundsInScreen(r)
        val kids = (0 until n.childCount).mapNotNull { n.getChild(it)?.let { c -> toNode(c) } }
        return UiNode(
            text = n.text?.toString().orEmpty(),
            desc = n.contentDescription?.toString().orEmpty(),
            resourceId = n.viewIdResourceName.orEmpty(),
            bounds = Rect(r.left, r.top, r.right, r.bottom),
            clickable = n.isClickable,
            children = kids,
        )
    }

    companion object {
        @Volatile var instance: WaveAccessibilityService? = null
    }
}
