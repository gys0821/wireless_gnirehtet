package io.github.gys0821.wgni.routeclient

import android.app.Activity
import android.content.Intent
import android.net.InetAddresses
import android.os.Bundle
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address

class MainActivity : Activity() {
    private val start by lazy { requireViewById<Button>(R.id.start) }
    private val stop by lazy { requireViewById<Button>(R.id.stop) }
    private val result by lazy { requireViewById<TextView>(R.id.result) }
    private val controls by lazy { requireViewById<LinearLayout>(R.id.controls) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.main)
        val pad = (20 * resources.displayMetrics.density).toInt()
        requireViewById<LinearLayout>(R.id.panel).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
            insets
        }
        stop.setOnClickListener { stopService(Intent(this, ProbeService::class.java)) }
        start.setOnClickListener {
            if (ProbeService.running) return@setOnClickListener
            fun text(id: Int) = requireViewById<EditText>(id).text.toString()
            fun checked(id: Int) = requireViewById<CheckBox>(id).isChecked
            val address = runCatching { InetAddresses.parseNumericAddress(text(R.id.ip)) }.getOrNull()
            val port = text(R.id.port).toIntOrNull() ?: 0
            val rounds = text(R.id.rounds).toIntOrNull() ?: 0
            val modes = buildString {
                if (checked(R.id.tcp)) append('t')
                if (checked(R.id.connected)) append('c')
                if (checked(R.id.unconnected)) append('u')
            }
            if (address !is Inet4Address || address.isAnyLocalAddress || address.isLoopbackAddress ||
                address.isLinkLocalAddress || address.isMulticastAddress || address.hostAddress.orEmpty() in
                setOf("10.0.0.2", "10.0.2.2", "255.255.255.255") || port !in 1..65535 ||
                rounds !in 1..100 || modes.isEmpty()) {
                Toast.makeText(this, R.string.invalid, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                startForegroundService(Intent(this, ProbeService::class.java)
                    .putExtra("ip", address.address).putExtra("port", port)
                    .putExtra("rounds", rounds).putExtra("modes", modes).putExtra("reuse", checked(R.id.reuse)))
            } catch (_: RuntimeException) {
                Toast.makeText(this, R.string.error, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val update = object : Runnable {
        override fun run() {
            val running = ProbeService.running
            start.isEnabled = !running
            stop.isEnabled = running
            for (i in 0 until controls.childCount) controls.getChildAt(i).isEnabled = !running
            if (result.text != ProbeService.report) result.text = ProbeService.report
            result.postDelayed(this, 250)
        }
    }

    override fun onStart() { super.onStart(); update.run() }
    override fun onStop() { result.removeCallbacks(update); super.onStop() }
}
