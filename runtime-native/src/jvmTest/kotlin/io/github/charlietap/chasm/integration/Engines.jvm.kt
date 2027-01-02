package io.github.charlietap.chasm.integration

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

actual val engines: Set<Engine> = setOf(NativeEngine())

actual val engineContext: CoroutineContext = EmptyCoroutineContext
