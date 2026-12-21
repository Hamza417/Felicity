package app.simple.felicity.engine.observers

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

class VolumeObserver(
        private val context: Context,
        private val ownerTag: String,
        private val onVolumeChanged: () -> Unit
) : ContentObserver(Handler(Looper.getMainLooper())), DefaultLifecycleObserver {

    private val TAG = "VolumeObserver"

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        super.onChange(selfChange, uri)
        onVolumeChanged()
    }

    override fun onCreate(owner: LifecycleOwner) {
        super.onCreate(owner)
        Log.d(TAG, "Registering volume observer for $ownerTag")
        context.contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI, true, this
        )
    }

    override fun onDestroy(owner: LifecycleOwner) {
        super.onDestroy(owner)
        Log.d(TAG, "Unregistering volume observer for $ownerTag")
        context.contentResolver.unregisterContentObserver(this)
    }
}
