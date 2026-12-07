package com.escala.intercom

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.escala.intercom.data.IntercomSettings
import com.escala.intercom.ui.MainScreen
import com.escala.intercom.ui.theme.IntercomTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IntercomSettings.init(this)
        enableEdgeToEdge()
        setContent {
            IntercomTheme {
                MainScreen()
            }
        }
    }
}
