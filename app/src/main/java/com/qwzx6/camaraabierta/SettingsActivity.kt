package com.qwzx6.camaraabierta

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.qwzx6.camaraabierta.databinding.ActivitySettingsBinding

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()

        binding.backButton.setOnClickListener { finish() }
        binding.aboutBody.text = getString(R.string.settings_about_body, BuildConfig.VERSION_NAME)
        binding.welcomeRow.setOnClickListener {
            startActivity(
                Intent(this, WelcomeActivity::class.java)
                    .putExtra(WelcomeActivity.EXTRA_RETURN_TO_SETTINGS, true)
            )
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
    }
}
