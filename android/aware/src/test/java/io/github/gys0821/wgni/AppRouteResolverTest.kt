package io.github.gys0821.wgni

import org.junit.Assert.*
import org.junit.Test

class AppRouteResolverTest {
    private val original = "a".repeat(64)
    private val replacement = "b".repeat(64)
    private val first = RouteChoice("net.test.mail", "Mailbox", RouteAppIdentity(10101, setOf(original)))
    private val second = RouteChoice("net.test.two", "Mailbox", RouteAppIdentity(10102, setOf(replacement)))
    private val shared = first.copy(packageName = "net.test.shared", label = "Shared")

    @Test fun nameAndPackageSearchAreIndependentAndSelectedPackagesSortFirst() {
        val edit = AppRouteDraft(listOf(first, second), AppRouteSelection())
        assertFalse(edit.snapshot().enabled)
        assertEquals(2, edit.search("MAILBOX").size)
        assertEquals(listOf(second), edit.search(" .TWO "))
        edit.select(second, true)
        assertEquals(listOf(second, first), edit.search(""))
        val saved = edit.snapshot()
        edit.select(first, true)
        assertEquals(2, edit.count)
        assertEquals(1, saved.rules.size)
        assertEquals(listOf(second.rule()), AppRouteDraft(listOf(first, second), saved).snapshot().rules)
        edit.select(second, false)
        assertEquals(listOf(first.rule()), edit.snapshot().rules)
    }

    @Test fun sharedUidIsOneSelectionAndConflictingAssignmentsAreRejected() {
        val edit = AppRouteDraft(listOf(first, shared, second), AppRouteSelection())
        assertTrue(edit.shared(first))
        assertEquals(listOf(first, shared), edit.search(".shared"))
        edit.select(first, true)
        assertTrue(edit.selected(shared))
        assertFalse(edit.selected(second))
        val rules = edit.snapshot().rules
        val policy = AppRouteResolver.snapshot(rules) { first.identity }
        assertEquals(setOf(first.packageName, shared.packageName), policy.packages)
        assertEquals("android-vpn", policy.keyFor(10101))
        assertEquals("direct", policy.keyFor(10102))
        assertEquals(setOf("direct", "android-vpn"), policy.requiredKeys)
        assertThrows(IllegalArgumentException::class.java) { policy.keyFor(-1) }
        assertThrows(IllegalStateException::class.java) {
            AppRouteResolver.snapshot(listOf(first.rule(), shared.rule().copy(key = "direct"))) { first.identity }
        }
        edit.select(shared, false)
        assertEquals(0, edit.count)
    }

    @Test fun resolveBySignedPackageAfterReinstallRatherThanReusingThePreviousUid() {
        val rules = listOf(first.rule())
        val previous = AppRouteResolver.snapshot(rules) { first.identity }
        val next = AppRouteResolver.snapshot(rules) { first.identity.copy(uid = 10777) }
        assertEquals("android-vpn", previous.keyFor(10101))
        assertEquals("direct", next.keyFor(10101))
        assertEquals("android-vpn", next.keyFor(10777))
        val saved = AppRouteSelection(true, rules)
        val reinstall = second.copy(identity = second.identity.copy(uid = 10101))
        val edit = AppRouteDraft(listOf(reinstall), saved)
        assertTrue(edit.review)
        assertFalse(edit.selected(reinstall))
        assertThrows(IllegalStateException::class.java) {
            AppRouteResolver.snapshot(rules) { error("removed package") }
        }
        assertThrows(IllegalStateException::class.java) {
            AppRouteResolver.snapshot(rules) { reinstall.identity }
        }
    }

    @Test fun rotationRequiresVerifiedHistoryAndMultipleSignersRequireTheFullSet() {
        val rotated = RouteAppIdentity(10101, setOf(replacement), setOf(original, replacement))
        val rules = listOf(first.rule())
        assertEquals("android-vpn", AppRouteResolver.snapshot(rules) { rotated }.keyFor(10101))
        val edited = AppRouteDraft(listOf(first.copy(identity = rotated)), AppRouteSelection(true, rules))
        assertEquals(setOf(replacement), edited.snapshot().rules.single().signers)
        val multi = rotated.copy(signers = setOf(replacement, original))
        assertTrue(multi.matches(setOf(original, replacement)))
        assertFalse(multi.matches(setOf(original)))
        assertFalse(rotated.matches(setOf(original, replacement)))
        val changed = first.copy(identity = rotated.copy(history = emptySet()))
        val rejected = AppRouteDraft(listOf(changed), AppRouteSelection(true, rules))
        assertTrue(rejected.review)
        assertEquals(0, rejected.count)
    }

    @Test fun revalidationBlocksPacketsUntilTheExactPackageSnapshotMatches() {
        val rule = first.rule()
        fun resolve(id: RouteAppIdentity) = AppRouteResolver.snapshot(listOf(rule)) { id }
        val original = resolve(first.identity)
        assertTrue(original.revalidate {
            assertFalse(original.usable)
            resolve(first.identity)
        })
        assertTrue(original.usable)
        val rotated = first.identity.copy(signers = setOf("b".repeat(64)), history = rule.signers)
        assertFalse(original.revalidate { resolve(rotated) })
        assertFalse(original.usable)
        assertFalse(original.revalidate { resolve(first.identity) })
        assertFalse(resolve(first.identity).revalidate { error("package unavailable") })
    }
}
