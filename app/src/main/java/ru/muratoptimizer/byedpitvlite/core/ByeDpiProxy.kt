package ru.muratoptimizer.byedpitvlite.core

class ByeDpiProxy {
    companion object {
        init {
            System.loadLibrary("byedpi")
        }
    }

    fun startProxy(args: Array<String>): Int = jniStartProxy(args)

    fun stopProxy(): Int = jniStopProxy()

    private external fun jniStartProxy(args: Array<String>): Int
    private external fun jniStopProxy(): Int
}
