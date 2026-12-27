package com.qwzx6.camaraabierta

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/**
 * Punto de entrada sin interfaz: decide si toca bienvenida o cámara.
 */
class RouterActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = if (Prefs(this).showWelcomeOnStart) WelcomeActivity::class.java else CameraActivity::class.java
        startActivity(Intent(this, target))
        finish()
    }
}
