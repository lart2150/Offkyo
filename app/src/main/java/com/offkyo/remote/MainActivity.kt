package com.offkyo.remote

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.offkyo.remote.ui.MainViewModel
import com.offkyo.remote.ui.OffkyoApp
import com.offkyo.remote.ui.theme.OffkyoTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OffkyoTheme { OffkyoApp(viewModel) }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onStart()
    }

    override fun onStop() {
        super.onStop()
        viewModel.onStop(isChangingConfigurations)
    }

    /** Phone volume keys step the receiver's volume while connected, like the official app. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val s = viewModel.state.value
        if (s.connected && s.power == true) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) viewModel.volumeUp() else viewModel.volumeDown()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
