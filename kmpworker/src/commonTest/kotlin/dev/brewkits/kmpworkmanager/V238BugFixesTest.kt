package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.domain.BgTaskIdProvider
import dev.brewkits.kmpworkmanager.workers.utils.SecurityValidator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Regression tests for the legacy identifier and security helpers. */
class V238BugFixesTest {

    // ─────────────────────────────────────────────────────────────────────────
    // BgTaskIdProvider — interface contract
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun BgTaskIdProvider_requiredBgTaskIds_returns_declared_IDs() {
        val provider = object : BgTaskIdProvider {
            override val requiredBgTaskIds: Set<String> = setOf(
                "com.example.sync-task",
                "com.example.upload-task"
            )
        }
        assertEquals(2, provider.requiredBgTaskIds.size)
        assertTrue(provider.requiredBgTaskIds.contains("com.example.sync-task"))
        assertTrue(provider.requiredBgTaskIds.contains("com.example.upload-task"))
    }

    @Test
    fun BgTaskIdProvider_missing_IDs_detection_pattern() {
        val factory = object : BgTaskIdProvider {
            override val requiredBgTaskIds: Set<String> = setOf("com.app.sync", "com.app.upload")
        }
        val permittedByInfoPlist = setOf("com.app.sync") // upload is missing
        val missing = factory.requiredBgTaskIds - permittedByInfoPlist
        assertEquals(setOf("com.app.upload"), missing)
    }

    @Test
    fun BgTaskIdProvider_empty_set_means_no_validation_required() {
        val factory = object : BgTaskIdProvider {
            override val requiredBgTaskIds: Set<String> = emptySet()
        }
        val permittedByInfoPlist = setOf<String>()
        val missing = factory.requiredBgTaskIds - permittedByInfoPlist
        assertTrue(missing.isEmpty(), "No IDs declared = no validation needed")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SecurityValidator — IPv6 compressed loopback (Fix v2.3.8)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun SecurityValidator_IPv6_compressed_loopback_forms_should_be_blocked() {
        // Standard compressed form — already caught by explicit check
        assertFalse(SecurityValidator.validateURL("http://[::1]/api"),              "::1 must be blocked")

        // Partial compressed forms that expand to 0:0:0:0:0:0:0:1 (loopback)
        assertFalse(SecurityValidator.validateURL("http://[0::1]/"),               "0::1 must be blocked")
        assertFalse(SecurityValidator.validateURL("http://[::0:0:0:1]/"),          "::0:0:0:1 must be blocked")
        assertFalse(SecurityValidator.validateURL("http://[0:0::1]/"),             "0:0::1 must be blocked")
        assertFalse(SecurityValidator.validateURL("http://[0:0:0::1]/"),           "0:0:0::1 must be blocked")
        assertFalse(SecurityValidator.validateURL("http://[0:0:0:0::1]/"),         "0:0:0:0::1 must be blocked")
        assertFalse(SecurityValidator.validateURL("http://[0:0:0:0:0::1]/"),       "0:0:0:0:0::1 must be blocked")
        assertFalse(SecurityValidator.validateURL("http://[0:0:0:0:0:0::1]/"),     "0:0:0:0:0:0::1 must be blocked")
        assertFalse(SecurityValidator.validateURL("http://[0:0:0:0:0:0:0:1]/"),   "fully expanded loopback must be blocked")

        // Valid public IPv6 must still pass
        assertTrue(SecurityValidator.validateURL("http://[2001:4860:4860::8888]/"), "Google public IPv6 DNS must pass")
        assertTrue(SecurityValidator.validateURL("http://[2606:4700:4700::1111]/"), "Cloudflare public IPv6 DNS must pass")
    }

    @Test
    fun SecurityValidator_expandIPv6_handles_edge_cases_gracefully() {
        // Multiple :: in one address (malformed) — must be rejected
        assertFalse(SecurityValidator.validateURL("http://[::1::1]/"),  "double :: is malformed → reject")
        // Empty address after scheme — must be rejected
        assertFalse(SecurityValidator.validateURL("http://[::]/"),      ":: alone expands to all-zeros, not loopback → pass or reject based on ipv6 check")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SecurityValidator — validateFilePath case-sensitivity (Fix v2.3.8)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun SecurityValidator_uppercase_percent_encoded_path_traversal_is_blocked() {
        assertFalse(SecurityValidator.validateFilePath("%2E%2E/etc/passwd"),   "%2E%2E must be blocked")
        assertFalse(SecurityValidator.validateFilePath("%2E%2E/%2E%2E/root"),  "chained %2E%2E must be blocked")
        assertFalse(SecurityValidator.validateFilePath("%252E%252E/secret"),   "double-encoded %252E must be blocked")
        assertFalse(SecurityValidator.validateFilePath("%2E%2e/mixed"),        "mixed-case must be blocked")
        assertFalse(SecurityValidator.validateFilePath("%5C%2E%2E"),           "%5C followed by %2E%2E must be blocked")
        assertTrue(SecurityValidator.validateFilePath("uploads/photo.jpg"),    "normal path must still pass")
        assertTrue(SecurityValidator.validateFilePath("data/2024/report.pdf"), "nested valid path must pass")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SecurityValidator — multi-@ UserInfo SSRF (Fix v2.3.8)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun SecurityValidator_multi_at_UserInfo_with_private_IP_in_middle_is_blocked() {
        assertFalse(SecurityValidator.validateURL("https://user:pass@127.0.0.1:80@api.example.com/"))
        assertFalse(SecurityValidator.validateURL("http://a@10.0.0.1@external.com/"))
        assertFalse(SecurityValidator.validateURL("http://x@192.168.1.1:8080@b.com/path"))
        assertFalse(SecurityValidator.validateURL("http://y@169.254.169.254@z.com/"))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SecurityValidator — DNS rebinding KDoc contract (conceptual test)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun SecurityValidator_public_domains_pass_at_validation_time() {
        // DNS rebinding happens AFTER validation; the validator can only check the hostname
        // as presented. This test documents the known limitation.
        assertTrue(SecurityValidator.validateURL("https://attacker-rebinding.example.com/api"),
            "Public domain passes — DNS rebinding is a network-layer concern, not validatable here")
    }
}
