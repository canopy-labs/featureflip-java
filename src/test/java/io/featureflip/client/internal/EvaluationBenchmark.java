package io.featureflip.client.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.featureflip.client.EvaluationContext;
import io.featureflip.client.EvaluationReason;
import io.featureflip.client.internal.model.FlagConfiguration;
import io.featureflip.client.internal.model.Segment;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-process flag-evaluation microbenchmark (hand-rolled, not JMH, so per-call p99 is measured the
 * same way as in the other server SDKs).
 *
 * <p>Measures {@link FlagEvaluator#evaluate} only: one flag against one context, flags/segments/context
 * pre-built. No network, no store lookup, no event queue. The five {@code bench-*} flagVectors in
 * the golden fixture supply the scenarios; each is correctness-gated against its {@code expected}
 * before timing.
 *
 * <p>Run from {@code packages/java-sdk}: {@code ./gradlew -q benchmarkEvaluation}. Override with
 * {@code FEATUREFLIP_BENCH_WARMUP} (default 100000) and {@code FEATUREFLIP_BENCH_ITERATIONS}
 * (default 200000). Not part of {@code test}/{@code check}.
 */
public final class EvaluationBenchmark {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Map<EvaluationReason, String> KIND_MAP = new HashMap<>();

    static {
        KIND_MAP.put(EvaluationReason.FLAG_DISABLED, "FlagDisabled");
        KIND_MAP.put(EvaluationReason.RULE_MATCH, "RuleMatch");
        KIND_MAP.put(EvaluationReason.FALLTHROUGH, "Fallthrough");
        KIND_MAP.put(EvaluationReason.PREREQUISITE_FAILED, "PrerequisiteFailed");
        KIND_MAP.put(EvaluationReason.FLAG_NOT_FOUND, "FlagNotFound");
        KIND_MAP.put(EvaluationReason.ERROR, "Error");
    }

    // Consumed results land here so the JIT cannot elide the timed call.
    private static long sink;

    private EvaluationBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        int warmup = envInt("FEATUREFLIP_BENCH_WARMUP", 100_000);
        int iterations = envInt("FEATUREFLIP_BENCH_ITERATIONS", 200_000);
        String runtime = System.getProperty("java.runtime.name") + " " + System.getProperty("java.runtime.version");

        JsonNode root;
        try (InputStream in = EvaluationBenchmark.class.getResourceAsStream("/golden/vectors.json")) {
            if (in == null) {
                System.err.println("golden/vectors.json must be on the test classpath");
                System.exit(2);
                return;
            }
            root = MAPPER.readTree(in);
        }

        int found = 0;
        for (JsonNode v : root.get("flagVectors")) {
            String id = v.get("id").asText();
            if (!id.startsWith("bench-")) {
                continue;
            }
            found++;
            runScenario(v, id, warmup, iterations, runtime);
        }
        if (found == 0) {
            System.err.println("no bench- flagVectors in fixture");
            System.exit(2);
        }
        System.err.println("sink=" + sink);
    }

    private static void runScenario(JsonNode v, String id, int warmup, int iterations, String runtime)
        throws Exception {
        List<FlagConfiguration> flagList = new ArrayList<>();
        Map<String, FlagConfiguration> allFlags = new HashMap<>();
        for (JsonNode fn : v.get("flags")) {
            FlagConfiguration fc = MAPPER.treeToValue(fn, FlagConfiguration.class);
            flagList.add(fc);
            allFlags.put(fc.getKey(), fc);
        }
        List<Segment> segmentList = new ArrayList<>();
        for (JsonNode sn : v.get("segments")) {
            segmentList.add(MAPPER.treeToValue(sn, Segment.class));
        }
        FlagStore store = new FlagStore();
        store.replace(flagList, segmentList);
        FlagEvaluator evaluator = new FlagEvaluator(store);

        JsonNode contextNode = v.get("context");
        EvaluationContext.Builder cb = contextNode.has("userId")
            ? EvaluationContext.builder(contextNode.get("userId").asText())
            : EvaluationContext.builder();
        JsonNode attrsNode = contextNode.get("attributes");
        if (attrsNode != null) {
            for (Map.Entry<String, JsonNode> e : attrsNode.properties()) {
                cb.set(e.getKey(), toObject(e.getValue()));
            }
        }
        EvaluationContext ctx = cb.build();

        FlagConfiguration flag = allFlags.get(v.get("flagKey").asText());
        if (flag == null) {
            System.err.println(id + ": flag missing from flags array");
            System.exit(1);
        }

        // Correctness gate.
        FlagEvaluator.Result r = evaluator.evaluate(flag, ctx, allFlags);
        JsonNode expected = v.get("expected");
        JsonNode reason = expected.get("reason");
        String gotKind = KIND_MAP.get(r.getReason());
        boolean ok = expected.get("variation").asText().equals(r.getVariationKey())
            && reason.get("kind").asText().equals(gotKind)
            && (!reason.has("ruleId") || reason.get("ruleId").asText().equals(r.getRuleId()));
        if (!ok) {
            System.err.println(id + ": mismatch: got variation=" + r.getVariationKey() + " kind=" + gotKind
                + " ruleId=" + r.getRuleId() + " expected=" + expected);
            System.exit(1);
        }

        long acc = 0;
        for (int i = 0; i < warmup; i++) {
            acc += evaluator.evaluate(flag, ctx, allFlags).getVariationKey().hashCode();
        }
        long[] durations = new long[iterations];
        for (int i = 0; i < iterations; i++) {
            long t0 = System.nanoTime();
            FlagEvaluator.Result res = evaluator.evaluate(flag, ctx, allFlags);
            long t1 = System.nanoTime();
            durations[i] = t1 - t0;
            acc += res.getVariationKey().hashCode();
        }
        sink += acc;

        Arrays.sort(durations);
        long sum = 0;
        for (long d : durations) {
            sum += d;
        }
        long p50 = durations[(int) Math.ceil(0.50 * iterations) - 1];
        long p99 = durations[(int) Math.ceil(0.99 * iterations) - 1];
        long mean = Math.round((double) sum / iterations);

        System.out.println("{\"featureflipBench\":1,\"sdk\":\"java\",\"scenario\":\"" + id
            + "\",\"warmup\":" + warmup + ",\"iterations\":" + iterations
            + ",\"p50Ns\":" + p50 + ",\"p99Ns\":" + p99 + ",\"meanNs\":" + mean
            + ",\"runtime\":" + MAPPER.writeValueAsString(runtime) + "}");
    }

    private static int envInt(String name, int def) {
        String s = System.getenv(name);
        return s == null || s.isEmpty() ? def : Integer.parseInt(s.trim());
    }

    private static Object toObject(JsonNode node) {
        if (node.isNull()) return null;
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonNode el : node) list.add(toObject(el));
            return list;
        }
        if (node.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : node.properties()) map.put(e.getKey(), toObject(e.getValue()));
            return map;
        }
        if (node.isBoolean()) return node.asBoolean();
        if (node.isIntegralNumber() && node.canConvertToLong()) return node.asLong();
        if (node.isNumber()) return node.asDouble();
        return node.asText();
    }
}
