package io.github.doubaoa11y

/** Ordered-broadcast protocol. Older modules omit this field. */
internal enum class ModuleRuntime {
    ROOT, MANAGER, INTEGRATED, UNKNOWN;

    companion object {
        const val EXTRA = "moduleRuntime"

        fun fromWire(value: String?): ModuleRuntime? = value?.let {
            entries.find { mode -> mode.name == it } ?: UNKNOWN
        }
    }
}
