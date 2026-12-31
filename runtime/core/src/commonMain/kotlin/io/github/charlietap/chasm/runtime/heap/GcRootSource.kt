package io.github.charlietap.chasm.runtime.heap

import io.github.charlietap.chasm.InternalChasmApi
import io.github.charlietap.chasm.gc.GcRootMarker

@InternalChasmApi
interface GcRootSource {

    /** Marks every word that can be a reference. The collector ignores those that are not. */
    fun visitRoots(marker: GcRootMarker)
}
