// SPDX-License-Identifier: Apache-2.0
// Programme de test du smoke de runtime-images/jvm (compilé par smoke.sh, jamais dans l'image).
//   compute      : un vrai calcul parallèle (nombre de premiers <= 200 000, attendu 17984) et le tas
//                  maximal vu par la JVM (doit suivre -XX:MaxRAMPercentage et la limite mémoire)
//   exit <n>     : System.exit(n), pour vérifier que tini rend le code de sortie de l'enfant
//   sleep        : attend SIGTERM ; le crochet d'arrêt prouve que tini relaie le signal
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
