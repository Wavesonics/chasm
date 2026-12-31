package io.github.charlietap.chasm.native

internal object ThreadStacks {
    private val known = ThreadLocal.withInitial { operatingSystem.currentStack() }

    fun lastKnown(): ThreadStack = known.get()

    fun measure(): ThreadStack = operatingSystem.currentStack().also(known::set)
}
