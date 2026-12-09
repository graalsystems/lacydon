// SPDX-License-Identifier: Apache-2.0
// Programme de test du smoke de runtime-images/jvm : un ActorSystem Apache Pekko (le remplaçant
// Apache-2.0 d'Akka, §3.25) qui additionne 1..1000 par messages. Attendu : pekko-sum=500500.
// Compilé par smoke.sh contre pekko-actor, jamais embarqué dans l'image.
import java.time.Duration;

import org.apache.pekko.actor.AbstractActor;
import org.apache.pekko.actor.ActorRef;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.actor.Props;
import org.apache.pekko.pattern.Patterns;

public class PekkoSmoke {
    static class Summer extends AbstractActor {
        private long sum;

        @Override
        public Receive createReceive() {
            return receiveBuilder()
                    .match(Integer.class, i -> sum += i)
                    .matchEquals("total", s -> getSender().tell(sum, getSelf()))
                    .build();
        }
    }

    public static void main(String[] args) throws Exception {
        ActorSystem system = ActorSystem.create("graal-smoke");
        ActorRef summer = system.actorOf(Props.create(Summer.class), "summer");
        for (int i = 1; i <= 1000; i++) {
            summer.tell(i, ActorRef.noSender());
        }
        Object total = Patterns.ask(summer, "total", Duration.ofSeconds(10)).toCompletableFuture().get();
        System.out.println("pekko-sum=" + total);
        system.terminate();
        system.getWhenTerminated().toCompletableFuture().get();
    }
}
