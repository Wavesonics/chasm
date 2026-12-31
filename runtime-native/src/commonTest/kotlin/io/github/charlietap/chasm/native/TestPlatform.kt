package io.github.charlietap.chasm.native

expect fun environmentVariable(name: String): String?

/** Runs [action] on another thread after a delay. The function returned waits for it, and fails if it failed. */
expect fun afterDelay(
    milliseconds: Int,
    action: () -> Unit,
): () -> Unit
