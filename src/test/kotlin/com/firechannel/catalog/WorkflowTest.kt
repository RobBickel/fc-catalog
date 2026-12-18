package com.firechannel.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** docs/architecture.md §6.2: one workflow, with per-source policy deciding which gates are automatic. */
class WorkflowTest {
    @Test fun `the happy path runs received to published`() {
        val path = listOf(Status.RECEIVED, Status.PROCESSING, Status.IN_REVIEW, Status.APPROVED, Status.PUBLISHED)
        path.zipWithNext().forEach { (a, b) -> assertTrue(Workflow.allows(a, b), "$a -> $b") }
    }

    @Test fun `nothing skips review or processing`() {
        assertFalse(Workflow.allows(Status.RECEIVED, Status.PUBLISHED))
        assertFalse(Workflow.allows(Status.PROCESSING, Status.PUBLISHED))
        assertFalse(Workflow.allows(Status.IN_REVIEW, Status.PUBLISHED))
    }

    @Test fun `failures retry, rejections go back to review after edits`() {
        assertTrue(Workflow.allows(Status.PROCESSING, Status.FAILED))
        assertTrue(Workflow.allows(Status.FAILED, Status.PROCESSING))
        assertTrue(Workflow.allows(Status.IN_REVIEW, Status.REJECTED))
        assertTrue(Workflow.allows(Status.REJECTED, Status.IN_REVIEW))
    }

    @Test fun `published titles can be unpublished, taken down, and restored`() {
        assertTrue(Workflow.allows(Status.PUBLISHED, Status.UNPUBLISHED))
        assertTrue(Workflow.allows(Status.UNPUBLISHED, Status.PUBLISHED))
        assertTrue(Workflow.allows(Status.PUBLISHED, Status.TAKEN_DOWN))
        assertTrue(Workflow.allows(Status.TAKEN_DOWN, Status.PUBLISHED))
        assertFalse(Workflow.allows(Status.TAKEN_DOWN, Status.UNPUBLISHED))
    }

    @Test fun `an auto-publish source walks every gate, in order, as the policy`() {
        assertEquals(listOf(Status.IN_REVIEW, Status.APPROVED, Status.PUBLISHED), Workflow.autoPublish(Status.PROCESSING))
        assertEquals(emptyList(), Workflow.autoPublish(Status.PUBLISHED))
    }
}
