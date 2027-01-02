package io.github.paopaonb666.agentbase.core.budget;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 按每百万 token 单价计算成本（微美元）。配置示例：
 * {"deepseek:deepseek-chat":{"input":0.27,"output":1.10},"*":{"input":0.5,"output":1.5}}
 */
public final class CostCalculator {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final Map<String, double[]> pricing = new LinkedHashMap<>();
    private double[] fallback = new double[] {0.5, 1.5};

    public CostCalculator() {}

    public static CostCalculator fromJson(String json) {
        CostCalculator c = new CostCalculator();
        if (json == null || json.isBlank()) {
            return c;
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            root.fields().forEachRemaining(e -> {
                double input = e.getValue().path("input").asDouble(0.5);
                double output = e.getValue().path("output").asDouble(1.5);
                if ("*".equals(e.getKey())) {
                    c.fallback = new double[] {input, output};
                } else {
                    c.pricing.put(e.getKey(), new double[] {input, output});
                }
            });
            return c;
        } catch (Exception e) {
            throw new IllegalArgumentException("LLM_PRICING_JSON 非法: " + e.getMessage(), e);
        }
    }

    public long micros(String provider, String model, int inputTokens, int outputTokens) {
        double[] p = pricing.getOrDefault(provider + ":" + model, fallback);
        double usd = inputTokens / 1_000_000.0 * p[0] + outputTokens / 1_000_000.0 * p[1];
        return Math.max(0, Math.round(usd * 1_000_000));
    }

    public long estimateMicros(String provider, String model, int inputTokens, int outputTokens) {
        return micros(provider, model, inputTokens, outputTokens);
    }
}
