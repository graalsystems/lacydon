// SPDX-License-Identifier: Apache-2.0
// Test program of the runtime-images/jvm smoke: an Apache Pekko ActorSystem (the
// Apache-2.0 replacement of Akka, §3.25) that adds 1..1000 through messages. Expected: pekko-sum=500500.
// Compiled by smoke.sh against pekko-actor, never bundled in the image.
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
