package io.github.gys0821.wgni

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.Signature
import java.security.MessageDigest
import java.util.Collections

// One immutable snapshot for a sharing session. A new transfer must negotiate
// its own table even when the selected packages and UIDs have not changed.
internal class RoutePolicy(
    byUid: Map<Int, String>, apps: Map<String, RouteAppIdentity> = emptyMap()
) {
    private val rules = byUid.toMap()
    private val identities = apps.toMap()
    // Compare only the packages sharing a UID. Build this index once on
    // the resolver worker, before an edit visits the live flow table.
    private val appsByUid = identities.entries.groupBy { it.value.uid }
        .mapValues { (_, entries) -> entries.toSet() }
    val packages: Set<String> = Collections.unmodifiableSet(identities.keys)
    val requiredKeys: Set<String> = Collections.unmodifiableSet(setOf(APP_DIRECT_KEY) + rules.values)

    // Only the service main thread changes this gate. A failed check never
    // installs a new UID snapshot into an existing transfer.
    // A package check may suspend and then resume this very same policy.
    // Responses already waiting for a UID must not span that interval.
    @Volatile var approval: Any? = Any()
        private set
    val usable get() = approval != null

    @Synchronized fun invalidate() { approval = null }

    fun sameIdentity(fresh: RoutePolicy?) = fresh != null &&
        fresh.identities == identities && fresh.rules == rules

    fun sameRoute(uid: Int, next: RoutePolicy) =
        keyFor(uid) == next.keyFor(uid) && appsByUid[uid] == next.appsByUid[uid]

    fun resumeVerified(fresh: RoutePolicy?): Boolean {
        val verified = sameIdentity(fresh)
        synchronized(this) { approval = if (verified) Any() else null }
        return verified
    }

    fun revalidate(resolve: () -> RoutePolicy?): Boolean {
        if (!usable) return false
        invalidate()
        val fresh = try { resolve() } catch (_: Exception) { null }
        return resumeVerified(fresh)
    }

    fun keyFor(uid: Int): String {
        require(uid >= 0)
        return rules[uid] ?: APP_DIRECT_KEY
    }
}

internal data class RouteAppIdentity(
    val uid: Int, val signers: Set<String>, val history: Set<String> = emptySet()
) {
    // Android supports key rotation only for a single signer. Multi-signer
    // packages must match the complete current set, regardless of its order.
    fun matches(saved: Set<String>) = signers == saved ||
        (signers.size == 1 && saved.size == 1 && saved.single() in history)
}

internal data class RouteChoice(
    val packageName: String, val label: String, val identity: RouteAppIdentity
) {
    fun rule() = AppRouteRule(packageName, identity.signers)
}

internal class AppRouteResolver(private val context: Context) {
    private val pm = context.packageManager

    // Only the picker and enabled receiver use this query. The manifest declares the
    // launcher intent below. Other builds deliberately omit package queries.
    @android.annotation.SuppressLint("QueryPermissionsNeeded")
    private fun launcherPackages(): Set<String> {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0).mapNotNullTo(linkedSetOf()) {
            it.activityInfo?.packageName?.takeUnless { name -> name == context.packageName }
        }
    }

    private fun fingerprint(signature: Signature): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
        val chars = "0123456789abcdef"
        return buildString(64) {
            for (byte in bytes) {
                append(chars[(byte.toInt() ushr 4) and 15])
                append(chars[byte.toInt() and 15])
            }
        }
    }

    private fun identity(name: String): RouteAppIdentity {
        val info = pm.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES)
        val app = checkNotNull(info.applicationInfo)
        check(app.enabled && app.uid >= 0 && info.packageName == name)
        val signing = checkNotNull(info.signingInfo)
        val current = signing.apkContentsSigners.orEmpty().map(::fingerprint).toSet()
        check(current.isNotEmpty())
        val history = if (signing.hasMultipleSigners()) emptySet()
            else signing.signingCertificateHistory.orEmpty().map(::fingerprint).toSet()
        return RouteAppIdentity(app.uid, current, history)
    }

    // Called by the picker worker. The service resolves only selected packages.
    fun choices(): List<RouteChoice> = launcherPackages().mapNotNull { name ->
        try {
            val app = pm.getApplicationInfo(name, 0)
            RouteChoice(name, app.loadLabel(pm).toString(), identity(name))
        } catch (_: PackageManager.NameNotFoundException) {
            null // Uninstalled during enumeration.
        } catch (_: IllegalStateException) {
            null // Never select a disabled package or an unverifiable signer.
        }
    }

    fun resolve(): RoutePolicy? = resolve(AppRouteStore(context).read())

    fun resolve(selection: AppRouteSelection): RoutePolicy? {
        if (!selection.enabled) return null
        try {
            val launchable = launcherPackages()
            return snapshot(selection.rules) { name ->
                check(name in launchable)
                identity(name)
            }
        } catch (_: Exception) {
            error("App routing policy needs review")
        }
    }

    companion object {
        fun snapshot(rules: List<AppRouteRule>, lookup: (String) -> RouteAppIdentity): RoutePolicy {
            check(rules.isNotEmpty())
            val keys = mutableMapOf<Int, String>()
            val apps = mutableMapOf<String, RouteAppIdentity>()
            for (rule in rules) {
                check(rule.packageName !in apps)
                val app = lookup(rule.packageName)
                check(app.matches(rule.signers))
                apps[rule.packageName] = app
                val previous = keys.put(app.uid, rule.key)
                check(previous == null || previous == rule.key)
            }
            return RoutePolicy(keys, apps)
        }
    }
}
