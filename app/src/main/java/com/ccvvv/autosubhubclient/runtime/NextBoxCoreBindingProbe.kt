package com.ccvvv.autosubhubclient.runtime

import dev.efah.nextbox.libbox.Libbox

/**
 * Compile-time smoke probe for the pinned NextBox libbox AAR.
 * Runtime integration is intentionally kept separate until this binding
 * compiles and packages successfully on the test branch.
 */
internal object NextBoxCoreBindingProbe {
    fun coreVersion(): String = Libbox.version()
}
