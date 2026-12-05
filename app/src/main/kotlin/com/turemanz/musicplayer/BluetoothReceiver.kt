package com.turemanz.musicplayer

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BluetoothReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("shift_music_prefs", Context.MODE_PRIVATE)
        val autoPlay = prefs.getBoolean("bt_auto_play", true)
        if (!autoPlay) return

        val action = intent.action ?: return
        var shouldStart = false

        if (action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
            val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            if (state == BluetoothProfile.STATE_CONNECTED) {
                shouldStart = true
            }
        } else if (action == BluetoothDevice.ACTION_ACL_CONNECTED) {
            shouldStart = true
        }

        if (shouldStart) {
            val svcIntent = Intent(context, MusicPlaybackService::class.java).apply {
                this.action = MusicPlaybackService.ACTION_BT_AUTO_PLAY
            }
            try {
                ContextCompat.startForegroundService(context, svcIntent)
            } catch (_: Exception) {
            }
        }
    }
}
