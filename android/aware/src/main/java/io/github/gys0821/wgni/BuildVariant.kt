package io.github.gys0821.wgni

// Only a build with a custom Application can supply a receiver packet gate.
internal interface BuildVariant {
    fun install(activity: MainActivity)
    fun prepareReceiver(activity: MainActivity): Boolean
    fun receiverGate(): () -> PacketGate
}
