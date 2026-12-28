package io.github.gys0821.wgni.relay;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;

abstract class Flow {
    final VpnRelay relay;
    final Ipv4.Key key;
    final SelectionKey selection;
    long activeAt;

    Flow(VpnRelay relay, SelectionKey selection, Ipv4.Key key) {
        this.relay = relay;
        this.selection = selection;
        this.key = key;
        activeAt = relay.now();
    }

    abstract void input(Ipv4 packet) throws IOException;
    abstract void ready(int operations, ByteBuffer scratch) throws IOException;
    abstract long deadline();
    abstract void maintain(long now);

    void aborted() {
        close();
    }

    final void close() {
        selection.cancel();
        try {
            selection.channel().close();
        } catch (IOException ignored) { }
    }
}
