package com.vick.toycamera

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import com.vick.toycamera.ui.CameraScreen
import com.vick.toycamera.ui.ChooseScreen
import com.vick.toycamera.ui.NewShotScreen
import com.vick.toycamera.ui.SavedShotScreen

class MainActivity : ComponentActivity() {
    private val model: CameraViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(darkColorScheme(primary = Color(0xFFF4B942), onPrimary = Color(0xFF2A1D00))) {
                val pending = model.pending
                val choosing = model.choosing
                val last = model.lastShot
                when {
                    pending != null -> NewShotScreen(model, pending)
                    choosing != null -> ChooseScreen(model, choosing)
                    model.reviewing && last != null -> SavedShotScreen(last) { model.reviewing = false }
                    else -> CameraScreen(model)
                }
            }
        }
    }
}
