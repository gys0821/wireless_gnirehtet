package io.github.gys0821.wgni

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.PersistableBundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import java.util.UUID

// Local onboarding is specific to this provider. Receiver rules, transport
// selection and reapproval never need a profile name, a command or a key.
internal class OpenVpnSetup(private val screen: WgniActivity, private val enabled: () -> Boolean) {
    private val backend get() = (screen.application as? AppRoutePlatform)?.vpnProvider
    private val canSetUp get() = enabled() && Link.canEditAppRoutes && !screen.isFinishing && !screen.isDestroyed
    private var prompt: AlertDialog? = null
    private var request: Long? = null
    private var granted = false
    private var pendingClip: String? = null
    private var clearOnFocus = false
    private fun button(id: Int) = screen.findViewById<View>(id)
    private fun notice(label: Int) = Toast.makeText(screen, label, Toast.LENGTH_LONG).show()

    fun bind() {
        button(R.id.vpn_copy_code).setOnClickListener { confirmCopy() }
        button(R.id.vpn_start_bridge).setOnClickListener { requestStart() }
        button(R.id.vpn_open_client).setOnClickListener {
            if (!enabled()) return@setOnClickListener
            try {
                val app = screen.packageManager.getLaunchIntentForPackage("de.blinkt.openvpn")
                if (app != null) screen.startActivity(app) else notice(R.string.vpn_settings_missing)
            } catch (_: RuntimeException) {
                notice(R.string.vpn_settings_missing)
            }
        }
    }

    fun render() {
        if (!canSetUp) {
            prompt?.dismiss()
            request = null
        }
        if (!enabled()) return
        val provider = backend ?: return
        val status = provider.status()
        val label = when (status) {
            "NOT_PAIRED" -> R.string.vpn_pair_needed
            "PAIR_INVALID", "PAIR_REJECTED" -> R.string.vpn_pair_failed
            "OPENVPN_NOT_FOUND" -> R.string.vpn_settings_missing
            "PAIRED" -> if (provider.installed()) R.string.vpn_pair_saved else R.string.vpn_settings_missing
            "UP" -> R.string.vpn_stream_ready
            "OTHER_VPN" -> R.string.vpn_history_bridge_owner
            "WAIT", "DIAL", "VERIFYING" -> R.string.vpn_stream_pending
            else -> R.string.vpn_stream_missing
        }
        screen.findViewById<TextView>(R.id.vpn_bridge_status).apply {
            val value = screen.getString(label)
            if (text != value) text = value
        }
        button(R.id.vpn_copy_code).visibility = if (canSetUp) View.VISIBLE else View.GONE
        button(R.id.vpn_instructions).visibility = if (canSetUp) View.VISIBLE else View.GONE
        button(R.id.vpn_start_bridge).visibility =
            if (canStart(status)) View.VISIBLE else View.GONE
    }

    private fun canStart(status: String?) =
        canSetUp && status == "PAIRED" && RelaySettings(screen).autoStart

    private fun requestStart() {
        if (request != null || !canStart(backend?.status())) return
        if (!TermuxRelay.available(screen)) return notice(R.string.termux_unavailable)
        request = Link.sessionVersion
        granted = screen.checkSelfPermission(TermuxRelay.PERMISSION) == PackageManager.PERMISSION_GRANTED
        if (granted) dispatch()
        else screen.requestPermissions(arrayOf(TermuxRelay.PERMISSION), BRIDGE_PERMISSION)
    }

    fun permissionResult(code: Int, results: IntArray) {
        if (code != BRIDGE_PERMISSION || request == null) return
        granted = results.singleOrNull() == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            request = null
            notice(R.string.termux_permission)
        } else if (enabled()) dispatch()
    }

    fun resume() {
        if (granted) dispatch()
    }

    private fun dispatch() {
        val session = request
        request = null
        granted = false
        if (session != Link.sessionVersion || !canStart(backend?.status())) return
        notice(TermuxRelay.startBridge(screen) ?: R.string.vpn_bridge_requested)
    }

    private fun confirmCopy() {
        if (!canSetUp || prompt != null) return
        val session = Link.sessionVersion
        prompt = AlertDialog.Builder(screen)
            .setTitle(R.string.vpn_copy_code)
            .setMessage(R.string.vpn_copy_warning)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.vpn_copy_code) { source, _ ->
                if (source === prompt && canSetUp && session == Link.sessionVersion) copy()
            }
            .setOnDismissListener { if (it === prompt) prompt = null }
            .show()
    }

    private fun copy() {
        try {
            val marker = UUID.randomUUID().toString()
            val clip = ClipData.newPlainText("WGNI OpenVPN", checkNotNull(backend).pairingCode())
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
                putString(CLIP_MARKER, marker)
            }
            screen.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            pendingClip = marker
            render()
        } catch (_: Exception) {
            notice(R.string.vpn_pair_failed)
        }
    }

    fun pause() {
        prompt?.dismiss()
        prompt = null
        clearOnFocus = pendingClip != null
    }

    // Wait for focus on return from Termux. Never clear a replacement clip.
    fun onFocus() {
        if (!clearOnFocus) return
        val marker = pendingClip ?: return
        try {
            val clipboard = screen.getSystemService(ClipboardManager::class.java)
            if (clipboard.primaryClipDescription?.extras?.getString(CLIP_MARKER) == marker)
                clipboard.clearPrimaryClip()
            clearOnFocus = false
            pendingClip = null
        } catch (_: SecurityException) {
            // Clipboard access is limited to the focused application.
        }
    }

    private companion object {
        const val BRIDGE_PERMISSION = 814
        const val CLIP_MARKER = "io.github.gys0821.wgni.openvpn.clip"
    }
}
