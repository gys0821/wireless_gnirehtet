package io.github.gys0821.wgni

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import java.io.File
import java.util.concurrent.TimeUnit

internal var SharedPreferences.skipClassicVisibility: Boolean
    get() = getBoolean("classic_skip_visibility", false)
    set(value) { edit().putBoolean("classic_skip_visibility", value).apply() }

internal data class SavedClassicProvider(val address: String, val alias: String, val savedAt: Long) {
    fun label() = if (alias.isBlank()) address else "$alias ($address)"
    override fun toString() = "SavedClassicProvider"
}

// Even a manually entered address is only a connection hint. Both devices
// must authenticate with fresh nonces before opening the relay.
internal class ClassicMemory(
    private val context: Context,
    private val codes: FixedCodes = FixedCodes(context),
    private val now: () -> Long = System::currentTimeMillis
) {
    companion object {
        private const val TIME_DIGITS = 16
        private const val ADDRESS_LENGTH = 17
        private const val PREFIX = TIME_DIGITS + ADDRESS_LENGTH
        const val ALIAS_LENGTH = 32
        private const val MAX_DEVICES = 32
        private const val MAX_BYTES = MAX_DEVICES * (PREFIX + 3 * ALIAS_LENGTH + 1)
        private val lifetime = TimeUnit.DAYS.toMillis(7)
        private val controls = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+")
        private fun file(dir: File) = AtomicFile(File(dir, "receiver.classic"))

        private fun forkList(dir: File) = AtomicFile(File(dir, "classic.providers"))
        private fun forkSingle(dir: File) = AtomicFile(File(dir, "classic.provider"))

        private fun erase(record: AtomicFile) {
            record.delete()
            check(!record.baseFile.exists())
        }

        // Remove older formats first so an interrupted deletion never
        // promotes a superseded address after the last device was removed.
        private fun clearFork(dir: File) {
            erase(forkSingle(dir))
            erase(forkList(dir))
        }

        internal fun clear(dir: File) {
            clearFork(dir)
            erase(file(dir))
        }
    }

    private val preferences get() = context.getSharedPreferences("choices", Context.MODE_PRIVATE)
    val hasSavedTarget get() = useSaved && devices().isNotEmpty()
    var useSaved: Boolean
        get() = preferences.getBoolean("classic_saved_connect", true)
        set(value) { preferences.edit().putBoolean("classic_saved_connect", value).apply() }

    // Serialize with FixedCodes edits across instances. A delayed save from
    // an old connection must not repopulate a forgotten or replaced code.
    private fun associatedData(code: String?): ByteArray {
        check(codes.exists(false))
        val saved = codes.read(false)
        if (code != null) require(PairCode.parseFixed(code) == saved)
        return byteArrayOf(1, 3) + saved.toByteArray()
    }

    // The fork encrypted addresses with the same device key but without a
    // timestamp or receiver code. Import only after checking the saved code,
    // start the seven-day lifetime once and bind the result to that code.
    private fun migrateFork(aad: ByteArray): List<SavedClassicProvider> {
        val dir = context.noBackupFilesDir
        val list = forkList(dir)
        val single = forkSingle(dir)
        val time = now()
        val devices = try {
            when {
                list.baseFile.isFile -> {
                    // First line is the selection. Subsequent lines are address, tab, alias.
                    val value = codes.decrypt(list, byteArrayOf(1, 4), 0..MAX_BYTES)
                    val selected = value.substringBefore('\n').trim().uppercase()
                    value.lineSequence().drop(1).mapNotNull { line ->
                        val address = line.substringBefore('\t').trim().uppercase()
                        if (!BluetoothAdapter.checkBluetoothAddress(address)) return@mapNotNull null
                        val alias = cleanAlias(line.substringAfter('\t', ""))
                        SavedClassicProvider(address, alias, time)
                    }.distinctBy { it.address }.sortedByDescending { it.address == selected }
                        .take(MAX_DEVICES).toList()
                }
                single.baseFile.isFile -> {
                    val address = codes.decrypt(single, byteArrayOf(1, 3), ADDRESS_LENGTH..ADDRESS_LENGTH).uppercase()
                    if (!BluetoothAdapter.checkBluetoothAddress(address)) return emptyList()
                    listOf(SavedClassicProvider(address, "", time))
                }
                else -> return emptyList()
            }
        } catch (_: Exception) {
            // A damaged newer list must never expose a superseded single hint.
            return emptyList()
        }
        write(aad, devices)
        return devices
    }

    // Selected device first. Each line extends the old timestamp + address
    // record with an optional alias, so old one-device files need no rewrite.
    private fun read(aad: ByteArray): List<SavedClassicProvider> {
        val record = file(context.noBackupFilesDir)
        if (!record.baseFile.isFile) return migrateFork(aad)
        val value = try {
            codes.decrypt(record, aad, PREFIX..MAX_BYTES)
        } catch (_: Exception) {
            // Ignore a corrupt file or one restored under a different code.
            return emptyList()
        }
        val time = now()
        val entries = value.lines()
        val valid = entries.mapNotNull { line ->
            if (line.length !in PREFIX..PREFIX + ALIAS_LENGTH) return@mapNotNull null
            val saved = line.take(TIME_DIGITS).toLongOrNull(16) ?: return@mapNotNull null
            if (saved !in 0..time || time - saved >= lifetime) return@mapNotNull null
            val address = line.substring(TIME_DIGITS, PREFIX)
            if (!BluetoothAdapter.checkBluetoothAddress(address)) return@mapNotNull null
            SavedClassicProvider(address, line.drop(PREFIX), saved)
        }.distinctBy { it.address }.take(MAX_DEVICES)
        if (valid.size != entries.size) write(aad, valid)
        return valid
    }

    private fun write(aad: ByteArray, devices: List<SavedClassicProvider>) {
        val dir = context.noBackupFilesDir
        if (devices.isEmpty()) return clear(dir)
        val value = devices.take(MAX_DEVICES).joinToString("\n") {
            it.savedAt.toString(16).padStart(TIME_DIGITS, '0') + it.address + it.alias
        }
        codes.encrypt(file(dir), aad, value)
        // FixedCodes verifies the replacement bytes before returning.
        clearFork(dir)
    }

    fun devices(code: String? = null): List<SavedClassicProvider> = synchronized(ClassicMemory) {
        try {
            val dir = context.noBackupFilesDir
            if (file(dir).baseFile.isFile || forkList(dir).baseFile.isFile || forkSingle(dir).baseFile.isFile) {
                read(associatedData(code))
            } else emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun load(code: String): BluetoothDevice? {
        if (!useSaved) return null
        val selected = devices(code).firstOrNull() ?: return null
        return try {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(selected.address)
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun edit(code: String? = null, modify: (List<SavedClassicProvider>) -> List<SavedClassicProvider>) =
        synchronized(ClassicMemory) {
            val aad = associatedData(code)
            val devices = read(aad)
            write(aad, modify(devices))
        }

    private fun cleanAlias(alias: String) = alias.replace(controls, " ").trim().take(ALIAS_LENGTH)

    private fun remember(code: String?, address: String, alias: String?) {
        val normalized = address.trim().uppercase()
        require(BluetoothAdapter.checkBluetoothAddress(normalized))
        edit(code) { devices ->
            val old = devices.firstOrNull { it.address == normalized }
            val name = alias?.let(::cleanAlias) ?: old?.alias.orEmpty()
            listOf(SavedClassicProvider(normalized, name, now())) + devices.filterNot { it == old }
        }
    }

    fun save(code: String, device: BluetoothDevice) {
        try {
            remember(code, device.address, null)
        } catch (_: Exception) {
            // An unavailable keystore or disk cannot interrupt a live tunnel.
        }
    }

    fun add(address: String, alias: String) = remember(null, address, alias)

    fun select(address: String) = edit { devices ->
        val normalized = address.trim().uppercase()
        devices.sortedByDescending { it.address == normalized }
    }

    fun rename(address: String, alias: String) = edit { devices ->
        val normalized = address.trim().uppercase()
        devices.map { if (it.address == normalized) it.copy(alias = cleanAlias(alias)) else it }
    }

    fun remove(address: String) = edit { devices ->
        val normalized = address.trim().uppercase()
        devices.filterNot { it.address == normalized }
    }

    fun forget() = synchronized(ClassicMemory) { clear(context.noBackupFilesDir) }
}
