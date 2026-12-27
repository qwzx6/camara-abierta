package com.qwzx6.camaraabierta

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.qwzx6.camaraabierta.databinding.ActivityWelcomeBinding

class WelcomeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWelcomeBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityWelcomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()

        val prefs = Prefs(this)
        val returnToSettings = intent.getBooleanExtra(EXTRA_RETURN_TO_SETTINGS, false)
        binding.doNotShowAgain.isChecked = !prefs.showWelcomeOnStart

        binding.startButton.setOnClickListener {
            prefs.showWelcomeOnStart = !binding.doNotShowAgain.isChecked
            if (!returnToSettings) {
                startActivity(Intent(this, CameraActivity::class.java))
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            }
            finish()
        }
    }

    companion object {
        const val EXTRA_RETURN_TO_SETTINGS = "return_to_settings"
    }
}
