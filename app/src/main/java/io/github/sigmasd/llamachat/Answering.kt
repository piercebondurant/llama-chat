package io.github.sigmasd.llamachat

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * Keeps answers going when the user leaves the app: Android cuts a background app off the network, so
 * while any answer runs a foreground service (a quiet "answering" notification) keeps the app in front, and the phone
 * is kept from sleeping, but not while all of them wait for the user's tap.
 */
object Answering {
    private lateinit var app: Context
    private var running = 0
    /** The service was started and Android let it: the app keeps the network off screen too. */
    private var kept = false
    /** Of what runs, how many wait for the user's tap. */
    private var waits = 0
    private lateinit var lock: android.os.PowerManager.WakeLock
    /** Starts of [AnswerService] that haven't reached it yet: Android ends the app if it's stopped before then. */
    private var coming = 0
    const val CHANNEL = "answering"
    private const val CHANNEL_TAP = "tap"
    private const val TAP_ID = 3

    fun init(context: Context) {
        app = context.applicationContext
        lock = app.getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "llamachat:answering").apply { setReferenceCounted(false) }
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Answering", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_TAP, "Waiting for your OK", NotificationManager.IMPORTANCE_HIGH))
        // Whether any of the app's screens shows: a step waiting for a tap is told when none does.
        (app as android.app.Application).registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                if (shown++ == 0 && waiting == null) app.getSystemService(NotificationManager::class.java).cancel(TAP_ID)
            }

            override fun onActivityStopped(activity: android.app.Activity) {
                if (--shown == 0) waiting?.let(::notifyTap)
            }

            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
    }

    private var shown = 0

    /** One of the app's screens shows. */
    val visible get() = shown > 0

    /** The app goes on by itself: one of its screens shows, or something runs that keeps it going. */
    val up get() = visible || running > 0 && kept

    /** The phone stays awake while something runs that doesn't wait for a tap ([AWAKE] at most, should an end be missed). */
    private fun awake() {
        if (running > waits) lock.acquire(AWAKE) else if (lock.isHeld) lock.release()
    }

    private const val AWAKE = 2 * 3600_000L

    /** Something ended and an answer is about to go on from it: the app is kept going from one to the other (main thread). */
    fun bridge() {
        started()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(::ended, 3_000)
    }

    private var waiting: String? = null

    /**
     * A step waits for the user's tap ([what] it is), or no longer does (null). Said with a notification
     * when the app isn't on screen, since the answer stands still until then.
     */
    fun waitingFor(what: String?) {
        waiting = what
        waits = maxOf(0, waits + if (what == null) -1 else 1)
        awake()
        if (what == null) return app.getSystemService(NotificationManager::class.java).cancel(TAP_ID)
        if (shown == 0) notifyTap(what)
    }

    /** An answer paused after [steps] steps, in [chat] (null: not one the history has): said like a step waiting for a tap. */
    fun paused(chat: String?, steps: Int) {
        if (shown == 0) notifyTap("$steps steps so far: tap Continue in the chat to let it go on.", chat)
    }

    private fun notifyTap(what: String, chat: String? = null) {
        val nm = app.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(app, TAP_ID, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_CHAT, chat), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(
            TAP_ID,
            NotificationCompat.Builder(app, CHANNEL_TAP)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Llama Chat needs your OK")
                .setContentText(what)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    /** An answer started (main thread). */
    fun started() {
        if (running++ == 0) {
            // Refused when the app is already in the background (a scheduled run: its job has the network).
            try {
                app.startForegroundService(Intent(app, AnswerService::class.java))
                coming++
                kept = true
            } catch (_: Exception) {
            }
        }
        awake()
    }

    /** An answer ended (main thread); one over before the service came up (held back at once) leaves stopping to [arrived]. */
    fun ended() {
        if (running > 0) running--
        if (running == 0) {
            kept = false
            if (coming == 0) app.stopService(Intent(app, AnswerService::class.java))
        }
        awake()
    }

    /** Android stopped the service: what runs goes on only while the app shows. */
    fun timedOut() {
        kept = false
    }

    /** The service is up, its notification showing (main thread): whether an answer still needs it. */
    fun arrived(): Boolean {
        if (coming > 0) coming--
        return running > 0 || coming > 0
    }
}

class AnswerService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, Answering.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Llama Chat is answering…")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .build()
        ServiceCompat.startForeground(
            this, 2, n,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        if (!Answering.arrived()) stopSelf()
        return START_NOT_STICKY
    }

    /** Android's limit for a day of this (6 hours, from Android 15): it must stop, or the app is ended. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Answering.timedOut()
        stopSelf()
    }
}
