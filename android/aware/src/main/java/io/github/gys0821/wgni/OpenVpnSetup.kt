package io.github.gys0821.wgni

import android.app.AlertDialog
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.PersistableBundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import java.util.UUID
import kotlin.concurrent.thread

// Local onboarding is specific to this provider. Receiver rules, transport
// selection and reapproval never need a profile name, a command or a key.
internal class OpenVpnSetup(private val screen: WgniActivity, private val enabled: () -> Boolean) {
    private val backend get() = (screen.application as? AppRoutePlatform)?.vpnProvider
    private val canSetUp get() = enabled() && Link.canEditAppRoutes && !screen.isFinishing && !screen.isDestroyed
    private var prompt: AlertDialog? = null
    private var request: Long? = null
    private var granted = false
    private enum class Task { READ, COPY, START }
    private class Work(val task: Task, val session: Long = Link.sessionVersion)
    private var work: Work? = null
    private var idleStatus: String? = null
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

    // Only user-initiated COPY may create a key. A pending operation can
    // deliver neither the code nor a command to a replacement activity/session.
    private fun load(task: Task) {
        val provider = backend ?: return
        if (!canSetUp || (work != null && work?.task != Task.READ)) return
        val op = Work(task)
        work = op
        thread(name = "WGNI OpenVPN setup") {
            val result = runCatching {
                val code = if (task == Task.COPY) provider.pairingCode() else null
                val status = provider.status()
                val installed = status == "PAIRED" && provider.installed()
                Triple(status, installed, code)
            }
            screen.runOnUiThread {
                if (work !== op) return@runOnUiThread
                work = null
                if (!canSetUp || op.session != Link.sessionVersion) return@runOnUiThread
                val (status, installed, code) = result.getOrElse { Triple("PAIR_INVALID", false, null) }
                idleStatus = if (status == "PAIRED" && !installed) "CLIENT_MISSING" else status
                render()
                when {
                    result.isFailure && task != Task.READ -> notice(R.string.vpn_pair_failed)
                    code != null -> copy(code)
                    task == Task.START && canStart() -> notice(TermuxRelay.startBridge(screen) ?: R.string.vpn_bridge_requested)
                }
            }
        }
    }

    fun render() {
        val editable = canSetUp
        if (!editable) {
            prompt?.dismiss()
            prompt = null
            work = null
            idleStatus = null
            request = null
        }
        if (!enabled()) return
        if (editable && idleStatus == null && work == null) load(Task.READ)
        val status = if (editable) idleStatus else backend?.liveStatus()
        val label = when (status) {
            "NOT_PAIRED" -> R.string.vpn_pair_needed
            "PAIR_INVALID", "PAIR_REJECTED" -> R.string.vpn_pair_failed
            "OPENVPN_NOT_FOUND" -> R.string.vpn_settings_missing
            "PAIRED" -> R.string.vpn_pair_saved
            "CLIENT_MISSING" -> R.string.vpn_settings_missing
            null -> if (editable) R.string.app_routes_waiting else R.string.vpn_not_used
            "UP" -> R.string.vpn_stream_ready
            "OTHER_VPN" -> R.string.vpn_history_bridge_owner
            "WAIT", "DIAL", "VERIFYING" -> R.string.vpn_stream_pending
            else -> R.string.vpn_stream_missing
        }
        screen.findViewById<TextView>(R.id.vpn_bridge_status).apply {
            val value = screen.getString(label)
            if (text != value) text = value
        }
        button(R.id.vpn_copy_code).visibility = if (editable) View.VISIBLE else View.GONE
        button(R.id.vpn_instructions).visibility = if (editable) View.VISIBLE else View.GONE
        button(R.id.vpn_start_bridge).visibility =
            if (canStart()) View.VISIBLE else View.GONE
    }

    private fun canStart() = canSetUp &&
        (idleStatus == "PAIRED" || idleStatus == "CLIENT_MISSING") && RelaySettings(screen).autoStart

    private fun requestStart() {
        if (request != null || work != null || !canStart()) return
        if (!TermuxRelay.available(screen)) return notice(R.string.termux_unavailable)
        request = Link.sessionVersion
        granted = screen.checkSelfPermission(TermuxRelay.PERMISSION) == PackageManager.PERMISSION_GRANTED
        if (granted) dispatch()
        else try {
            screen.requestPermissions(arrayOf(TermuxRelay.PERMISSION), BRIDGE_PERMISSION)
        } catch (_: RuntimeException) {
            request = null
            notice(R.string.termux_permission)
        }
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
        if (session == Link.sessionVersion && canSetUp && RelaySettings(screen).autoStart) load(Task.START)
    }

    private fun confirmCopy() {
        if (!canSetUp || prompt != null || (work != null && work?.task != Task.READ)) return
        val session = Link.sessionVersion
        prompt = AlertDialog.Builder(screen)
            .setTitle(R.string.vpn_copy_code)
            .setMessage(R.string.vpn_copy_warning)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.vpn_copy_code) { source, _ ->
                if (source === prompt && canSetUp && session == Link.sessionVersion) load(Task.COPY)
            }
            .setOnDismissListener { if (it === prompt) prompt = null }
            .show()
    }

    private fun copy(code: String) {
        try {
            OpenVpnClipboard.put(screen, code)
        } catch (_: Exception) {
            notice(R.string.vpn_pair_failed)
        }
    }

    fun pause() {
        prompt?.dismiss()
        prompt = null
        idleStatus = null
        work = null
        OpenVpnClipboard.release()
    }

    private companion object {
        const val BRIDGE_PERMISSION = 814
    }
}

// Retain only an opaque marker in private preferences. Android restricts
// clipboard access to focused windows, so clear on returning from Termux,
// including after rotation or process recreation. Never clear another clip.
internal object OpenVpnClipboard {
    private const val MARKER = "io.github.gys0821.wgni.openvpn.clip"
    private var held = false
    private fun prefs(context: Context) = context.getSharedPreferences("choices", Context.MODE_PRIVATE)

    fun put(context: Context, code: String) {
        val marker = UUID.randomUUID().toString()
        val clip = ClipData.newPlainText("WGNI OpenVPN", code)
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
            putString(MARKER, marker)
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        prefs(context).edit().putString(MARKER, marker).apply()
        held = true
    }

    fun release() { held = false }

    fun onFocus(context: Context) {
        if (held) return
        try {
            val prefs = prefs(context)
            val marker = prefs.getString(MARKER, null) ?: return
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            if (clipboard.primaryClipDescription?.extras?.getString(MARKER) == marker)
                clipboard.clearPrimaryClip()
            prefs.edit().remove(MARKER).apply()
        } catch (_: ClassCastException) {
            // A damaged marker is never authority to clear a clipboard.
            prefs(context).edit().remove(MARKER).apply()
        } catch (_: SecurityException) {
            // Retry on a later focus change.
        }
    }
}
