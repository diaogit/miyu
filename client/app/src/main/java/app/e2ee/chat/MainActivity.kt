package app.e2ee.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import app.e2ee.chat.ui.Root

class MainActivity : ComponentActivity() {

    private val viewModel: ChatViewModel by viewModels()

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        // FLAG_SECURE: no screenshots, and the app is excluded from the recents
        // thumbnail, so plaintext never lands in another app's screenshot.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Notifications.ensureChannels(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        SharedInbox.sweep(this)
        handleIntent(intent)
        setContent { Root(viewModel) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent?.getStringExtra(EXTRA_CONVERSATION)?.let { pendingConversation.value = it }
        SharedInbox.ingest(this, intent)
    }

    override fun onStart() {
        super.onStart()
        viewModel.engine.appVisible = true
        viewModel.engine.replenishPreKeys()
        viewModel.engine.start()

        val engine = viewModel.engine
        if (engine.vault.serviceEnabled && !engine.vault.powerSaver) {
            ChatService.start(this)
            PollWorker.disable(this)
        } else if (engine.vault.powerSaver) {
            ChatService.stop(this)
            PollWorker.enable(this)
        }
    }

    override fun onStop() {
        super.onStop()
        viewModel.engine.appVisible = false

        // With the service on, keep the socket in the service. In power-saver the
        // worker takes over; otherwise nothing runs while backgrounded.
        val engine = viewModel.engine
        if (!engine.vault.serviceEnabled || engine.vault.powerSaver) {
            viewModel.engine.stop()
        }
    }

    companion object {
        const val EXTRA_CONVERSATION = "conversation"
        val pendingConversation = MutableStateFlow<String?>(null)
    }
}
