package app.e2ee.chat

import android.app.Application
import androidx.lifecycle.AndroidViewModel

class ChatViewModel(app: Application) : AndroidViewModel(app) {
    val engine = EngineProvider.get(app)
}
