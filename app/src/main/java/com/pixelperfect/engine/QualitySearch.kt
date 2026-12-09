package com.pixelperfect.engine

/** Pure, monotone-assumption searches over encoder quality. Callers should memoise [predicate]s. */
object QualitySearch {
    /**
     * Smallest quality in [lo, hi] for which [passes] holds. If even [hi] fails, tries (hi, maxQ] and
     * returns the smallest passing value there. Null when nothing up to [maxQ] passes.
     */
    fun smallestPassing(lo: Int, hi: Int, maxQ: Int, passes: (Int) -> Boolean): Int? {
        var l: Int; var h: Int
        if (passes(hi)) { l = lo; h = hi } else {
            if (maxQ <= hi || !passes(maxQ)) return null
            l = hi + 1; h = maxQ
        }
        while (l < h) {
            val mid = (l + h) ushr 1
            if (passes(mid)) h = mid else l = mid + 1
        }
        return h
    }

    /** Highest quality in [lo, hi] for which [fits] holds (fits is true for low quality), or null. */
    fun largestFitting(lo: Int, hi: Int, fits: (Int) -> Boolean): Int? {
        if (!fits(lo)) return null
        var l = lo; var h = hi
        while (l < h) {
            val mid = (l + h + 1) ushr 1
            if (fits(mid)) l = mid else h = mid - 1
        }
        return l
    }
}
