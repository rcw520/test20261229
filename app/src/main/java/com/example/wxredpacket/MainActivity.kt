package com.example.wxredpacket

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        status = findViewById(R.id.status)
        findViewById<Button>(R.id.btn_open_settings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        bindSwitch(R.id.sw_enabled, Prefs.ENABLED)
        bindSwitch(R.id.sw_notify, Prefs.WATCH_NOTIFY)
        bindSwitch(R.id.sw_list, Prefs.WATCH_LIST)
        bindSwitch(R.id.sw_back, Prefs.AUTO_BACK)
        bindSwitch(R.id.sw_skip_self, Prefs.SKIP_SELF)
        bindSwitch(R.id.sw_debug, Prefs.DEBUG_DUMP, false)

        val delayText = findViewById<TextView>(R.id.delay_text)
        val seek = findViewById<SeekBar>(R.id.seek_delay)
        seek.max = 3000
        seek.progress = Prefs.delay(this)
        delayText.text = "拆红包延迟：${seek.progress} ms"
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                delayText.text = "拆红包延迟：$p ms"
                Prefs.setDelay(this@MainActivity, p)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
    }

    override fun onResume() {
        super.onResume()
        status.text = if (isServiceEnabled()) "✅ 无障碍服务已开启" else "❌ 无障碍服务未开启，请点击下方按钮开启"
    }

    private fun bindSwitch(id: Int, key: String, def: Boolean = true) {
        val sw = findViewById<Switch>(id)
        sw.isChecked = Prefs.bool(this, key, def)
        sw.setOnCheckedChangeListener { _, v -> Prefs.setBool(this, key, v) }
    }

    private fun isServiceEnabled(): Boolean {
        val me = ComponentName(this, RedPacketService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.split(':').any { it.equals(me, ignoreCase = true) }
    }
}
