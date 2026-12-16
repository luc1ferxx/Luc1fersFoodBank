import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.GroupState;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.apache.kafka.common.errors.NotEnoughReplicasException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;

/** Runs only inside the disposable Compose network. Uses the application's Kafka client. */
public final class KafkaProbe {
    private static final String BOOTSTRAP = "kafka1:9092,kafka2:9092,kafka3:9092";
    private static final String ORDERS = "order-events";
    private static final ConfigResource ORDER_CONFIG = new ConfigResource(ConfigResource.Type.TOPIC, ORDERS);
    private static final String NORMAL = "lab-durable";
    private static final String STRICT = "lab-strict";

    public static void main(String[] args) throws Exception {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", BOOTSTRAP,
                "default.api.timeout.ms", 8000, "request.timeout.ms", 5000))) {
            switch (args[0]) {
                case "ready" -> {
                    var cluster = admin.describeCluster();
                    require("MkU3OEVBNTcwNTJENDM2Qk".equals(cluster.clusterId().get()), "Unexpected cluster");
                    var nodes = cluster.nodes().get().stream().map(Node::id).sorted().toList();
                    require(nodes.equals(List.of(1, 2, 3)), "Expected three brokers, saw " + nodes);
                    System.out.println("brokers=3");
                }
                case "group" -> group(admin, args[1], args[2]);
                case "require-isr" -> {
                    requireLab(admin);
                    require(minimum(admin) == 2, "Expected order minISR=2");
                    for (var p : topic(admin, ORDERS).partitions()) {
                        require(p.isr().size() == 2 && p.replicas().size() == 3, "Expected degraded RF3 cluster");
                    }
                    System.out.println("min_isr=2");
                }
                case "block" -> setMinimum(admin, 3);
                case "release" -> setMinimum(admin, 2);
                case "prepare" -> {
                    require(minimum(admin) == 2, "Expected order minISR=2");
                    var orders = topic(admin, ORDERS);
                    int leader = orders.partitions().getFirst().leader().id();
                    var replicas = orders.partitions().getFirst().replicas().stream().map(Node::id).toList();
                    require(replicas.size() == 3, "Expected order replication factor 3");
                    admin.createTopics(List.of(
                            probeTopic(NORMAL, replicas, 2), probeTopic(STRICT, replicas, 3))).all().get();
                    System.out.printf("leader=%d partitions=%d%n", leader, orders.partitions().size());
                }
                case "topology" -> topology(admin, Integer.parseInt(args[1]));
                case "baseline" -> {
                    append(NORMAL, "before", 0);
                    append(STRICT, "before", 0);
                    System.out.println("accepted=2");
                }
                case "degraded" -> {
                    append(NORMAL, "during", 1);
                    expectInsufficientReplicas();
                    System.out.println("accepted=1 rejected=1");
                }
                case "verify" -> {
                    append(STRICT, "after", 1);
                    verify(NORMAL, List.of("before", "during"));
                    verify(STRICT, List.of("before", "after"));
                    System.out.println("verified=4");
                }
                default -> throw new IllegalArgumentException("Unknown operation");
            }
        }
    }

    private static void topology(Admin admin, int count) throws Exception {
        int leader = -1;
        for (String name : List.of(ORDERS, NORMAL, STRICT)) {
            for (var partition : topic(admin, name).partitions()) {
                require(partition.replicas().size() == 3, "Expected RF3 for " + name);
                if (partition.isr().size() != count || partition.leader() == null || partition.leader().id() < 1
                        || partition.isr().stream().noneMatch(n -> n.id() == partition.leader().id())) {
                    System.out.printf("pending=1 partition=%d isr=%d%n", partition.partition(), partition.isr().size());
                    return;
                }
                if (ORDERS.equals(name) && partition.partition() == 0) {
                    leader = partition.leader().id();
                }
            }
        }
        require(leader > 0, "Missing partition 0");
        System.out.printf("leader=%d isr=%d%n", leader, count);
    }

    private static void requireLab(Admin admin) throws Exception {
        require("MkU3OEVBNTcwNTJENDM2Qk".equals(admin.describeCluster().clusterId().get()), "Unexpected cluster");
        // Require the two fresh controls created by this run before touching the application's topic.
        for (String name : List.of(NORMAL, STRICT)) {
            var control = topic(admin, name);
            require(control.partitions().size() == 1 && control.partitions().getFirst().replicas().size() == 3,
                    "Missing lab fixture " + name);
        }
    }

    private static int minimum(Admin admin) throws Exception {
        var config = admin.describeConfigs(List.of(ORDER_CONFIG)).all().get().get(ORDER_CONFIG);
        return Integer.parseInt(config.get("min.insync.replicas").value());
    }

    private static void setMinimum(Admin admin, int value) throws Exception {
        requireLab(admin);
        var entry = new ConfigEntry("min.insync.replicas", Integer.toString(value));
        var change = new AlterConfigOp(entry, AlterConfigOp.OpType.SET);
        admin.incrementalAlterConfigs(Map.of(ORDER_CONFIG, List.of(change))).all().get();
        // Config propagation is asynchronous. Check two successive reads before handing control back.
        int hits = 0;
        for (int i = 0; i < 40; i++) {
            Thread.sleep(250);
            hits = minimum(admin) == value ? hits + 1 : 0;
            if (hits == 2) {
                System.out.printf("min_isr=%d%n", value);
                return;
            }
        }
        throw new IllegalStateException("Order minISR read-back failed for " + value);
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw new IllegalStateException(message);
        }
    }

    private static NewTopic probeTopic(String name, List<Integer> replicas, int minIsr) {
        return new NewTopic(name, Map.of(0, replicas))
                .configs(Map.of("min.insync.replicas", Integer.toString(minIsr)));
    }

    private static TopicDescription topic(Admin admin, String name) throws Exception {
        return admin.describeTopics(List.of(name)).topicNameValues().get(name).get();
    }

    // Each app service has exactly one container. Kafka reports the IP of the socket
    // that joined the group. Match it to service DNS inside the same private network.
    private static Map<String, Integer> applications() {
        var nodes = new HashMap<String, Integer>();
        for (int index = 1; index <= 3; index++) {
            try {
                for (var address : InetAddress.getAllByName("app" + index)) {
                    nodes.put(address.getHostAddress(), index);
                }
            } catch (UnknownHostException absent) {
                // A node can be down or outside this stage's scale.
            }
        }
        return nodes;
    }

    private static void group(Admin admin, String group, String topic) throws Exception {
        int members = 0;
        boolean stable = false;
        var owners = new HashMap<TopicPartition, Integer>();
        try {
            var description = admin.describeConsumerGroups(List.of(group)).describedGroups().get(group).get();
            members = description.members().size();
            stable = description.groupState() == GroupState.STABLE;
            var nodes = applications();
            for (var member : description.members()) {
                var node = nodes.getOrDefault(member.host().replaceFirst("^/", ""), 0);
                for (var tp : member.assignment().topicPartitions()) {
                    if (topic.equals(tp.topic()) && owners.put(tp, node) != null) {
                        stable = false;
                    }
                }
            }
        } catch (ExecutionException missing) {
            if (!(missing.getCause() instanceof GroupIdNotFoundException)) {
                throw missing;
            }
        }

        var starts = new HashMap<TopicPartition, OffsetSpec>();
        var ends = new HashMap<TopicPartition, OffsetSpec>();
        for (var p : topic(admin, topic).partitions()) {
            var tp = new TopicPartition(topic, p.partition());
            starts.put(tp, OffsetSpec.earliest());
            ends.put(tp, OffsetSpec.latest());
        }
        var first = admin.listOffsets(starts).all().get();
        var offsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get();
        var last = admin.listOffsets(ends).all().get();
        long committed = 0, end = 0, lag = 0;
        int uncommitted = 0;
        for (var tp : starts.keySet()) {
            var commit = offsets.get(tp);
            long start = first.get(tp).offset();
            long stop = last.get(tp).offset();
            System.out.printf("owner_%1$d=%2$d committed_%1$d=%3$d end_%1$d=%4$d ", tp.partition(),
                    owners.getOrDefault(tp, 0), commit == null ? -1L : commit.offset(), stop);
            end += stop;
            if (commit == null) {
                uncommitted++;
                lag += stop - start;
            } else {
                require(commit.offset() >= start && commit.offset() <= stop,
                        "Committed offset outside retained log: " + tp);
                committed += commit.offset();
                lag += stop - commit.offset();
            }
        }
        System.out.printf("stable=%d members=%d assigned=%d partitions=%d committed=%d end=%d lag=%d uncommitted=%d%n",
                stable ? 1 : 0, members, owners.size(), starts.size(), committed, end, lag, uncommitted);
    }

    private static void append(String topic, String message, long expectedOffset) throws Exception {
        try (var producer = new KafkaProducer<>(Map.of("bootstrap.servers", BOOTSTRAP, "acks", "all",
                "enable.idempotence", true, "request.timeout.ms", 4000, "delivery.timeout.ms", 12000,
                "max.block.ms", 8000), new StringSerializer(), new StringSerializer())) {
            long offset = producer.send(new ProducerRecord<>(topic, 0, "fixture", message)).get().offset();
            require(offset == expectedOffset, "Unexpected offset in " + topic + ": " + offset);
        }
    }

    private static void expectInsufficientReplicas() throws Exception {
        // A separate negative control disables retries to expose the broker error, not a generic timeout.
        try (var producer = new KafkaProducer<>(Map.of("bootstrap.servers", BOOTSTRAP, "acks", "all",
                "enable.idempotence", false, "retries", 0, "request.timeout.ms", 4000, "max.block.ms", 8000),
                new StringSerializer(), new StringSerializer())) {
            try {
                producer.send(new ProducerRecord<>(STRICT, 0, "fixture", "must-not-append")).get();
                throw new IllegalStateException("Broker unexpectedly wrote below minISR");
            } catch (ExecutionException rejected) {
                if (!(rejected.getCause() instanceof NotEnoughReplicasException)) {
                    throw rejected;
                }
            }
        }
    }

    private static void verify(String topic, List<String> expected) {
        var tp = new TopicPartition(topic, 0);
        try (var reader = new KafkaConsumer<>(Map.of("bootstrap.servers", BOOTSTRAP,
                "enable.auto.commit", false, "default.api.timeout.ms", 10000, "request.timeout.ms", 5000),
                new StringDeserializer(), new StringDeserializer())) {
            reader.assign(List.of(tp));
            reader.seek(tp, 0);
            require(reader.endOffsets(List.of(tp)).get(tp) == expected.size(), "Wrong log end for " + topic);
            var messages = new ArrayList<String>();
            long start = System.nanoTime();
            while (messages.size() < expected.size() && System.nanoTime() - start < Duration.ofSeconds(10).toNanos()) {
                reader.poll(Duration.ofMillis(500)).forEach(r -> messages.add(r.value()));
            }
            require(expected.equals(messages), "Unexpected records from " + topic + ": " + messages);
        }
    }
}
