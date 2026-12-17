package dev.yglasses.app

import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Marcador: la sesión "app" lo sustituye por el HUD real. */
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "Y-Glasses"; textSize = 32f; gravity = Gravity.CENTER })
    }
}
