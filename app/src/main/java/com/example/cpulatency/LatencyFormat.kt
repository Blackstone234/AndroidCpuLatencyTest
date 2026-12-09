package com.example.cpulatency

/**
 * "-1" means sched_getaffinity() failed and the mask is unknown. A device that
 * really has all 64 CPUs allowed would collide with this sentinel; no Android
 * SoC is close to that, so the ambiguity is documented rather than carried
 * through the API.
 */
const val MASK_UNKNOWN = -1L

/** Renders a 64-bit CPU mask as "0-3,6,8-9", "none" or "unknown". */
fun formatCpuRanges(mask: Long): String {
    if (mask == MASK_UNKNOWN) return "unknown"
    if (mask == 0L) return "none"

    val parts = ArrayList<String>()
    var start = -1
    var prev = -1
    for (i in 0 until 64) {
        if (((mask shr i) and 1L) == 0L) continue
        if (start < 0) {
            start = i
        } else if (i != prev + 1) {
            parts.add(if (start == prev) "$start" else "$start-$prev")
            start = i
        }
        prev = i
    }
    if (start >= 0) parts.add(if (start == prev) "$start" else "$start-$prev")
    return parts.joinToString(",")
}
