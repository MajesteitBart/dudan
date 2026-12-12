package nl.bartvandermeeren.dudan.data

import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val pushProvider: PushTransport = object : PushTransport {
    override suspend fun token(): String = withContext(Dispatchers.IO) {
        Tasks.await(FirebaseMessaging.getInstance().token)
    }

    override suspend fun revoke() {
        withContext(Dispatchers.IO) { Tasks.await(FirebaseMessaging.getInstance().deleteToken()) }
    }
}

class DudanMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = PushWorker.enqueue(this)

    override fun onMessageReceived(message: RemoteMessage) {
        val wake = PushWake.parse(message.data) ?: return
        PushWorker.enqueue(this, wake.id)
    }
}
