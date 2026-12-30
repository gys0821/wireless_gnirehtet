package io.github.gys0821.wgni.relay;

/**
 * Per-connection download credit for the local Aware leg. Start with the
 * relay's one/many flow budget. A busy socket can earn more room even if an
 * unrelated keepalive remains open. The peer's own window is enforced by
 * TcpFlow; neither endpoint negotiated window scaling.
 */
final class AwareWindow {
    private static final int MAX = 0xffff;
    private static final int STEP = Ipv4.MTU - 40;
    private static final int MIN = 4 * STEP;

    private int earned;
    private int ceiling = MAX;
    private int current;
    private int credit;

    int limit(int base) {
        if (base <= 0) return 0; // A paused queue always takes precedence.
        current = Math.min(ceiling, base + earned);
        return current;
    }

    // Only complete, newly acknowledged payload counts. Grow by at most one
    // segment per full window delivered, irrespective of the ACK frequency.
    void acknowledged(int bytes) {
        if (bytes <= 0 || current == 0 || current >= MAX) return;
        credit += bytes;
        if (credit >= current) {
            credit = 0;
            if (ceiling < MAX) ceiling = Math.min(MAX, ceiling + STEP);
            earned = Math.min(MAX, earned + STEP);
        }
    }

    // Once per loss episode. A later change in live connection count must
    // not let the flow bypass the reduced ceiling.
    void loss() {
        credit = 0;
        earned = 0;
        ceiling = Math.max(MIN, current / 2);
        current = ceiling;
    }
}
