package com.carplayer.app

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Legge il nome/numero dalla notifica di chiamata. È l'unico modo, per un'app che
 * non è il dialer di sistema, di sapere chi sta chiamando. Funziona solo se l'utente
 * attiva «Accesso alle notifiche» per CarPlayer (ingranaggio → CHIAMATE).
 */
class CallNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn?.notification ?: return
        if (n.category != Notification.CATEGORY_CALL) return
        CallInfo.set(
            sbn.packageName,
            n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val n = sbn?.notification ?: return
        if (n.category == Notification.CATEGORY_CALL) CallInfo.clear(sbn.packageName)
    }
}
