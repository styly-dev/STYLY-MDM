package com.styly.mdmclient

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigurationJournalTest {
    private val first = ConfigurationVersion("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "11111111-1111-4111-8111-111111111111")
    private val second = first.copy(packageId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
    private val updated = first.copy(revision = "22222222-2222-4222-8222-222222222222")

    @Test fun `successful revision applies again after reboot or another package attempt`() {
        val firstAttempt = ConfigurationAttempt(first, 133, "complete")
        val secondAttempt = ConfigurationAttempt(second, 133, "complete")
        val journal = ConfigurationJournal().withAttempt(firstAttempt)
        assertFalse(journal.shouldApply(first, 133, null))
        assertTrue(journal.shouldApply(second, 133, null))
        val restored = ConfigurationJournal.restore(journal.withAttempt(secondAttempt).encode())
        assertTrue(restored.shouldApply(first, 133, null))
        assertFalse(restored.shouldApply(second, 133, null))
        assertTrue(restored.shouldApply(second, 134, null))
        assertTrue(restored.shouldApply(updated, 133, null))
    }

    @Test fun `failed revision reapplies after another package attempt and after reboot`() {
        val results = JSONObject().put("brightness", settingOutcome("applied", 60))
            .put("wifi", settingOutcome("failed", reason = "UNREACHABLE"))
        val failed = ConfigurationAttempt(first, 133, "complete", results)
        val journal = ConfigurationJournal().withAttempt(failed)
            .withAttempt(ConfigurationAttempt(second, 133, "complete"))
        val restored = ConfigurationJournal.restore(journal.encode())
        assertTrue(restored.shouldApply(first, 133, null))
        assertTrue(restored.shouldApply(first, 134, null))
        val secondAppliedAfterReboot = restored.withAttempt(ConfigurationAttempt(second, 134, "complete"))
        assertTrue(secondAppliedAfterReboot.shouldApply(first, 134, null))
        assertFalse(secondAppliedAfterReboot.withAttempt(failed.copy(bootCount = 134)).shouldApply(first, 134, null))
        assertTrue(restored.shouldApply(first, 134, "retry-one"))
        assertTrue(restored.shouldApply(second, 134, null))
        assertTrue(restored.shouldApply(updated, 134, null))
        assertEquals("UNREACHABLE", restored.find(first)?.results?.getJSONObject("wifi")?.getString("reason"))
        assertNull(restored.withAttempt(ConfigurationAttempt(updated, 134)).find(first))
    }

    @Test fun `interrupted claim and consumed retries survive a process restart`() {
        val saved = ConfigurationAttempt(first, 133, retryIds = setOf("retry-one", "retry-two"))
        val restored = ConfigurationJournal.restore(ConfigurationJournal().withAttempt(saved).encode())
        val interrupted = requireNotNull(restored.find(first))
        assertEquals("interrupted", interrupted.status)
        assertFalse(restored.shouldApply(first, 133, null))
        assertTrue(restored.shouldApply(first, 134, null))
        assertFalse(restored.shouldApply(first, 134, "retry-one"))
        assertFalse(restored.shouldApply(first, 134, "retry-two"))
        assertTrue(restored.shouldApply(first, 134, "retry-three"))
        assertFalse(restored.shouldApply(second, 134, "retry-three"))
        val report = interrupted.report()
        assertEquals(first.packageId, report.getString("package_id"))
        assertEquals(first.revision, report.getString("revision"))
        assertFalse(report.has("boot_count"))
        assertFalse(report.has("retry_ids"))
        assertFalse(report.has("scalar_targets"))
    }

    @Test fun `explicit retry cannot replay a successful or unattempted revision`() {
        val journal = ConfigurationJournal().withAttempt(ConfigurationAttempt(first, 133, "complete"))
        assertFalse(journal.shouldApply(first, 133, "retry-one"))
        assertFalse(journal.shouldApply(first, 134, "retry-one"))
        assertFalse(journal.shouldApply(updated, 134, "retry-one"))
    }

    @Test fun `retry without a delivery or previous attempt is skipped`() {
        val decision = decidePendingDelivery(
            ConfigurationJournal(), first, 133, deliveryAutomatic = false, deliveryRetryId = "retry-one",
            reportedStatus = null, hasMapTransfer = false, cachedVersionFromEarlierBoot = null,
        )

        assertEquals(PendingDeliveryDecision.Skip, decision)
    }

    @Test fun `pending decision reports a prior result for a duplicate retry without applying`() {
        val failed = ConfigurationAttempt(
            first, 133, "complete",
            JSONObject().put("brightness", settingOutcome("failed", reason = "UPDATE_FAILED")),
            retryIds = setOf("retry-one"),
        )
        val journal = ConfigurationJournal().withAttempt(failed)

        val decision = decidePendingDelivery(
            journal, first, 133, deliveryAutomatic = false, deliveryRetryId = "retry-one",
            reportedStatus = "complete", hasMapTransfer = false, cachedVersionFromEarlierBoot = null,
        )

        assertEquals(PendingDeliveryDecision.ReportPrevious(failed), decision)
        assertEquals(setOf("retry-one"), journal.find(first)?.retryIds)
    }

    @Test fun `reported interrupted first claim accepts retry and reboot mode`() {
        val retryId = "retry-one"
        val decision = decidePendingDelivery(
            ConfigurationJournal(), first, 133, deliveryAutomatic = false, deliveryRetryId = retryId,
            reportedStatus = "interrupted", hasMapTransfer = false, cachedVersionFromEarlierBoot = first,
        )

        assertEquals(
            PendingDeliveryDecision.Apply(
                previous = null,
                retryId = retryId,
                bootReapply = false,
                overwriteScalars = true,
                checkExistingWifi = false,
                recoverMap = true,
                retainWifiAndIpd = false,
            ),
            decision,
        )
    }

    @Test fun `explicit retry keeps precedence over map delivery and reboot overlap`() {
        val previous = ConfigurationAttempt(
            first, 133, "complete",
            JSONObject().put("lbeMap", settingOutcome("failed", reason = "MAP_DOWNLOAD_FAILED")),
            retryIds = setOf("older-retry"), retryMapOnDelivery = true,
        )
        val journal = ConfigurationJournal().withAttempt(previous)
        val decision = decidePendingDelivery(
            journal, first, 134, deliveryAutomatic = false, deliveryRetryId = "retry-two",
            reportedStatus = "interrupted", hasMapTransfer = true, cachedVersionFromEarlierBoot = null,
        )

        assertEquals(
            PendingDeliveryDecision.Apply(
                previous = previous,
                retryId = "retry-two",
                bootReapply = false,
                overwriteScalars = true,
                checkExistingWifi = false,
                recoverMap = true,
                retainWifiAndIpd = false,
            ),
            decision,
        )
    }

    @Test fun `unpersisted live resume applies automatically then restart still requires retry`() {
        val previous = ConfigurationAttempt(
            first, 133, "interrupted", retryIds = setOf("retry-one"), bootReapply = true,
            resume = ConfigurationResume(overwriteScalars = true, checkExistingWifi = true),
        )
        val journal = ConfigurationJournal().withAttempt(previous)
        val liveDecision = decidePendingDelivery(
            journal, first, 133, deliveryAutomatic = false, deliveryRetryId = null,
            reportedStatus = "interrupted", hasMapTransfer = false, cachedVersionFromEarlierBoot = null,
        )
        assertEquals(
            PendingDeliveryDecision.Apply(
                previous = previous,
                retryId = null,
                bootReapply = true,
                overwriteScalars = true,
                checkExistingWifi = true,
                recoverMap = true,
                retainWifiAndIpd = true,
            ),
            liveDecision,
        )

        val restored = ConfigurationJournal.restore(journal.encode())
        assertNull(restored.find(first)?.resume)
        val restartedDecision = decidePendingDelivery(
            restored, first, 133, deliveryAutomatic = false, deliveryRetryId = null,
            reportedStatus = "interrupted", hasMapTransfer = false, cachedVersionFromEarlierBoot = null,
        )
        assertEquals(PendingDeliveryDecision.ReportPrevious(checkNotNull(restored.find(first))), restartedDecision)
        assertEquals(setOf("retry-one"), restored.find(first)?.retryIds)
    }

    @Test fun `map redelivery resumes while preserving accepted Wi-Fi without a second retry claim`() {
        val previous = ConfigurationAttempt(
            first, 133, "complete",
            JSONObject().put("wifi", settingOutcome("applied"))
                .put("lbeMap", settingOutcome("failed", reason = "MAP_DOWNLOAD_FAILED")),
            retryIds = setOf("retry-one"), retryMapOnDelivery = true,
        )
        val journal = ConfigurationJournal().withAttempt(previous)
        val decision = decidePendingDelivery(
            journal, first, 133, deliveryAutomatic = true, deliveryRetryId = null,
            reportedStatus = "complete", hasMapTransfer = true, cachedVersionFromEarlierBoot = null,
        )

        assertEquals(
            PendingDeliveryDecision.Apply(
                previous = previous,
                retryId = null,
                bootReapply = false,
                overwriteScalars = false,
                checkExistingWifi = true,
                recoverMap = false,
                retainWifiAndIpd = true,
            ),
            decision,
        )
        assertEquals(setOf("retry-one"), journal.find(first)?.retryIds)
    }

}
