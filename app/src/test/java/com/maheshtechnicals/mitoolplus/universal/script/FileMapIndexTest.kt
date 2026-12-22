package com.maheshtechnicals.mitoolplus.universal.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Audit F12: boot_a / boot_b must never answer for each other, whatever order the archive lists them. */
class FileMapIndexTest {
    private fun build(vararg n: String) = FileMapIndex<String>().also { i -> n.forEach { i.add(it, "src:$it") } }.build()

    @Test fun distinctSlotsKeepTheirOwnSource_inBothOrders() {
        for (order in listOf(arrayOf("boot_a.img", "boot_b.img"), arrayOf("boot_b.img", "boot_a.img"))) {
            val m = build(*order)
            assertEquals("src:boot_a.img", m["boot_a.img"]); assertEquals("src:boot_a.img", m["boot_a"])
            assertEquals("src:boot_b.img", m["boot_b.img"]); assertEquals("src:boot_b.img", m["boot_b"])
            assertFalse("bare name is ambiguous when both slots exist", m.containsKey("boot"))
        }
    }
    @Test fun slotlessImageServesBothSlotsAndBareName() {
        val m = build("boot.img")
        listOf("boot", "boot.img", "boot_a", "boot_b.img").forEach { assertEquals("src:boot.img", m[it]) }
    }
    @Test fun singleSlottedImageDoesNotAnswerForTheOtherSlot() {
        val m = build("boot_a.img")
        assertEquals("src:boot_a.img", m["boot"])
        assertFalse(m.containsKey("boot_b")); assertFalse(m.containsKey("boot_b.img"))
    }

    @Test fun caseVariantsKeepTheirOwnKeysInBothOrders() {
        for (order in listOf(arrayOf("Boot.img", "boot.img"), arrayOf("boot.img", "Boot.img"))) {
            val m = build(*order)
            assertEquals("src:boot.img", m["boot.img"])
            assertEquals("src:Boot.img", m["Boot.img"])
            assertEquals("src:boot.img", m["boot"])
        }
    }
}
