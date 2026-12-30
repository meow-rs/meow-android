package io.github.madeye.meow.preference

/**
 * The GitHub Releases update channel for non-Play builds, stored as the
 * [DataStore.updateChannel] string.
 */
enum class UpdateChannel {
    /** Official tagged releases (`/releases/latest`). */
    STABLE,

    /** Rolling `main` pre-release (`/releases/tags/Prerelease-Alpha`). */
    ALPHA,
    ;

    fun toWire(): String = name.lowercase()

    companion object {
        /** Unrecognised values — written by another build — fall back to [STABLE]. */
        fun fromWire(value: String): UpdateChannel =
            entries.firstOrNull { it.toWire().equals(value.trim(), ignoreCase = true) } ?: STABLE
    }
}
