package com.upscaler4k

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.upscaler4k.ui.UpscalerScreen
import com.upscaler4k.ui.UpscalerViewModel
import com.upscaler4k.ui.theme.UpscalerTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            UpscalerTheme {
                val viewModel: UpscalerViewModel = viewModel()
                UpscalerScreen(viewModel = viewModel)
            }
        }
    }
}
