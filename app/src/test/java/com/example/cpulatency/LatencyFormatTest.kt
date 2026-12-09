package com.example.cpulatency

import org.junit.Assert.assertEquals
import org.junit.Test

class LatencyFormatTest {

    @Test
    fun unknownMaskIsReportedAsUnknown() {
        assertEquals("unknown", formatCpuRanges(MASK_UNKNOWN))
    }

    @Test
    fun emptyMaskIsReportedAsNone() {
        assertEquals("none", formatCpuRanges(0L))
    }

    @Test
    fun singleCpu() {
        assertEquals("3", formatCpuRanges(1L shl 3))
    }

    @Test
    fun contiguousRange() {
        assertEquals("0-2", formatCpuRanges(0b111L))
    }

    @Test
    fun mixedRanges() {
        // bits 0, 2, 3 and 7
        assertEquals("0,2-3,7", formatCpuRanges(0b1000_1101L))
    }

    @Test
    fun highCpus() {
        assertEquals("63", formatCpuRanges(1L shl 63))
        assertEquals("60-63", formatCpuRanges(0xFL shl 60))
    }
}
