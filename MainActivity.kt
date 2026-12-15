package com.example.framegen

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK && res.data != null) {
                val i = Intent(this, FrameGenService::class.java)
                    .putExtra("code", res.resultCode)
                    .putExtra("data", res.data)
                startForegroundService(i)
                // Về màn hình chính / mở game
                moveTaskToBack(true)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val btn = Button(this).apply { text = "Bật Frame Gen" }
        setContentView(btn)

        btn.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
                return@setOnClickListener
            }
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            // Android 14+: chọn "Chia sẻ một ứng dụng" -> chỉ chọn game.
            // Như vậy overlay KHÔNG bị bắt lại (tránh vòng lặp phản hồi).
            captureLauncher.launch(mpm.createScreenCaptureIntent())
        }
    }
}
