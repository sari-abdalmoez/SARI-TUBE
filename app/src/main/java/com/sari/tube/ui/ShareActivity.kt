package com.sari.tube.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import com.sari.tube.engine.AppPrefs
import com.sari.tube.engine.MediaOption
import com.sari.tube.engine.UrlParser
import com.sari.tube.service.DownloadService

/** Small translucent share overlay; the launcher activity is never opened for ACTION_SEND. */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply {
                gravity = Gravity.BOTTOM
                width = WindowManager.LayoutParams.MATCH_PARENT
                height = WindowManager.LayoutParams.MATCH_PARENT
                dimAmount = 0.58f
            }
        }
        val text = if (intent?.action == Intent.ACTION_SEND) intent?.getStringExtra(Intent.EXTRA_TEXT) else null
        val url = text?.let { UrlParser.firstHttpUrl(it) }
        if (url == null) {
            Toast.makeText(this, "لا يوجد رابط صالح", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setContent {
            SariTheme {
                FormatSheet(url = url, onDismiss = { finish() }, onConfirm = { option: MediaOption ->
                    if (!AppPrefs.allowMobileData(this) && !AppPrefs.isOnWifiOrEthernet(this)) {
                        Toast.makeText(this, "التنزيل مقيّد على Wi-Fi حسب الإعدادات", Toast.LENGTH_LONG).show()
                    } else {
                        runCatching { DownloadService.start(this, url, option.selector, option.isAudio) }
                            .onSuccess { Toast.makeText(this, "بدأ التحميل", Toast.LENGTH_SHORT).show() }
                            .onFailure { Toast.makeText(this, "تعذر بدء التحميل: ${it.message ?: "خطأ غير معروف"}", Toast.LENGTH_LONG).show() }
                    }
                    finish()
                }, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
