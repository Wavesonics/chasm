package io.github.charlietap.chasm.native

expect fun environmentVariable(name: String): String?

/** Runs [action] with the setting [name] at [value]. */
expect fun withSetting(
    name: String,
    value: String,
    action: () -> Unit,
)

/** Runs [action] to its end on a thread with a stack of [bytes], and fails if it fails. */
expect fun onStackOf(
    bytes: Int,
    action: () -> Unit,
)

/** Runs [action] on another thread after a delay. The function returned waits for it, and fails if it failed. */
expect fun afterDelay(
    milliseconds: Int,
    action: () -> Unit,
): () -> Unit
