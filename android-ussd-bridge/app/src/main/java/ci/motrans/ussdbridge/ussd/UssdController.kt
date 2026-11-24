package ci.motrans.ussdbridge.ussd

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

// Orchestre une session USSD entre le serveur HTTP (fil bloquant) et le service
// d'accessibilite (fil d'evenements). Une seule session a la fois.
//
// Deux mecanismes :
//  - service d'accessibilite active -> navigation dans les menus (start + reply) ;
//  - sinon -> TelephonyManager.sendUssdRequest, en un seul coup (pas de reply).
object UssdController {
    private const val TAG = "UssdController"

    @Volatile
    var service: UssdAccessibilityService? = null

    private val sessionLock = ReentrantLock()
    @Volatile
    private var queue: LinkedBlockingQueue<UssdScreen>? = null
    @Volatile
    private var lastPushed: String? = null

    val accessibilityEnabled: Boolean get() = service != null

    // Appele par le service a chaque nouvel ecran USSD lu.
    fun onScreen(message: String, hasInput: Boolean) {
        val q = queue ?: return
        if (message == lastPushed) return
        lastPushed = message
        q.offer(UssdScreen(if (hasInput) UssdStatus.WAITING_INPUT else UssdStatus.COMPLETED, message))
    }

    fun onSessionError(error: String) {
        queue?.offer(UssdScreen(UssdStatus.FAILED, null, error))
    }

    fun start(context: Context, code: String, simSlot: Int?, timeoutMs: Long): UssdScreen {
        if (!sessionLock.tryLock()) {
            return UssdScreen(UssdStatus.FAILED, null, "une autre session USSD est en cours")
        }
        try {
            queue = LinkedBlockingQueue()
            lastPushed = null
            return if (service != null) {
                dial(context, code, simSlot)
                await(timeoutMs)
            } else {
                sendViaTelephony(context, code, simSlot, timeoutMs)
            }
        } catch (error: Exception) {
            Log.e(TAG, "start", error)
            return UssdScreen(UssdStatus.FAILED, null, error.message ?: "erreur interne")
        } finally {
            if (sessionLock.isHeldByCurrentThread) sessionLock.unlock()
        }
    }

    fun reply(input: String, timeoutMs: Long): UssdScreen {
        val active = service
            ?: return UssdScreen(UssdStatus.FAILED, null, "navigation impossible : service d'accessibilite desactive")
        lastPushed = null
        if (!active.submitInput(input)) {
            return UssdScreen(UssdStatus.FAILED, null, "champ de saisie USSD introuvable a l'ecran")
        }
        return await(timeoutMs)
    }

    // Prochain ecran (le dernier n'est pas rejoue).
    fun awaitNext(timeoutMs: Long): UssdScreen = await(timeoutMs)

    fun cancel() {
        service?.dismissDialog()
        queue = null
    }

    private fun await(timeoutMs: Long): UssdScreen {
        val screen = queue?.poll(timeoutMs, TimeUnit.MILLISECONDS)
        return screen ?: UssdScreen(UssdStatus.TIMEOUT, null, "pas de reponse de l'operateur")
    }

    // Identifiant d'abonnement de la puce (0 = SIM 1, 1 = SIM 2), ou null.
    @android.annotation.SuppressLint("MissingPermission")
    fun subscriptionId(context: Context, simSlot: Int?): Int? {
        if (simSlot == null) return null
        return try {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            sm.getActiveSubscriptionInfoForSimSlotIndex(simSlot)?.subscriptionId
        } catch (e: SecurityException) {
            null
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun phoneAccountFor(context: Context, simSlot: Int?): PhoneAccountHandle? {
        val subId = subscriptionId(context, simSlot) ?: return null
        return try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            telecom.callCapablePhoneAccounts.firstOrNull { tm.getSubscriptionId(it) == subId }
        } catch (e: SecurityException) {
            null
        }
    }

    private fun dial(context: Context, code: String, simSlot: Int?) {
        val uri = Uri.fromParts("tel", code, null)
        val intent = Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        phoneAccountFor(context, simSlot)?.let { intent.putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
        context.startActivity(intent)
    }

    // Repli sans accessibilite : une requete, une reponse (menus non geres).
    private fun sendViaTelephony(context: Context, code: String, simSlot: Int?, timeoutMs: Long): UssdScreen {
        val base = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val subId = subscriptionId(context, simSlot)
        val manager = if (subId != null) base.createForSubscriptionId(subId) else base
        val result = LinkedBlockingQueue<UssdScreen>(1)
        val handler = Handler(Looper.getMainLooper())
        val callback = object : TelephonyManager.UssdResponseCallback() {
            override fun onReceiveUssdResponse(tm: TelephonyManager, request: String, response: CharSequence) {
                result.offer(UssdScreen(UssdStatus.COMPLETED, response.toString()))
            }

            override fun onReceiveUssdResponseFailed(tm: TelephonyManager, request: String, failureCode: Int) {
                result.offer(UssdScreen(UssdStatus.FAILED, null, "USSD refuse (code $failureCode)"))
            }
        }
        try {
            manager.sendUssdRequest(code, callback, handler)
        } catch (error: SecurityException) {
            return UssdScreen(UssdStatus.FAILED, null, "permission telephone refusee")
        }
        return result.poll(timeoutMs, TimeUnit.MILLISECONDS)
            ?: UssdScreen(UssdStatus.TIMEOUT, null, "pas de reponse de l'operateur")
    }
}
