package com.arceusvault.keel.data

/** Which TrueNAS API shape a server speaks. Decided once per login. */
enum class ApiLevel {
    /** TrueNAS 25.10: plain key login, `pool.snapshot.*`, `zfs.pool.scan`, no LXC `container.*`. */
    V25_10,

    /** TrueNAS 26 and later. */
    MODERN;

    companion object {
        private val VERSION = Regex("""^(?:TrueNAS-(?:SCALE-)?)?(\d+)\.(\d+)""")

        /**
         * Level for a server without SCRAM, from `system.version_short` (e.g. `25.10.8`). Null means
         * it's older than 25.10 and unsupported. An unknown version counts as 25.10, the only
         * supported release without SCRAM.
         */
        fun of(version: String?): ApiLevel? {
            val m = version?.trim()?.let { VERSION.find(it) } ?: return V25_10
            val major = m.groupValues[1].toInt()
            val minor = m.groupValues[2].toInt()
            return when {
                major > 25 -> MODERN
                major == 25 && minor >= 10 -> V25_10
                else -> null
            }
        }
    }
}
