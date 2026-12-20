package local.hub;

import java.util.concurrent.ThreadLocalRandom;

final class Retry {
    private static final int[] SECONDS = {5, 15, 30, 60, 120, 240, 300};

    static int delay(int previousFailures) {
        int base = SECONDS[Math.min(previousFailures, SECONDS.length - 1)];
        return Math.min(300, base + ThreadLocalRandom.current().nextInt(1 + base / 5));
    }
}
