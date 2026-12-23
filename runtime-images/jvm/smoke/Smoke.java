// SPDX-License-Identifier: Apache-2.0
// Test program of the runtime-images/jvm smoke (compiled by smoke.sh, never in the image).
//   compute      : a real parallel computation (number of primes <= 200,000, expected 17984) and the maximum
//                  heap seen by the JVM (must follow -XX:MaxRAMPercentage and the memory limit)
//   exit <n>     : System.exit(n), to check that tini returns the exit code of the child
//   sleep        : waits for SIGTERM; the shutdown hook proves that tini relays the signal
import java.util.stream.LongStream;

public class Smoke {
    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "compute";
        switch (mode) {
            case "compute" -> {
                long n = LongStream.rangeClosed(2, 200_000).parallel().filter(Smoke::prime).count();
                System.out.println("primes<=200000=" + n);
                System.out.println("maxHeapMiB=" + Runtime.getRuntime().maxMemory() / 1048576);
                System.out.println("user.name=" + System.getProperty("user.name"));
            }
            case "exit" -> System.exit(Integer.parseInt(args[1]));
            case "sleep" -> {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("shutdown-hook")));
                System.out.println("ready");
                Thread.sleep(600_000);
            }
            default -> throw new IllegalArgumentException(mode);
        }
    }

    static boolean prime(long n) {
        for (long d = 2; d * d <= n; d++) {
            if (n % d == 0) {
                return false;
            }
        }
        return true;
    }
}
