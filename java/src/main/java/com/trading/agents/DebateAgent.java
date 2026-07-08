package com.trading.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.model.AnalysisResult;
import com.trading.model.DebateResult;
import com.trading.model.TradingState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 多空辩论Agent - Bull/Bear辩论 + Judge裁决
 *
 * 面试要点：
 * - 对抗式分析减少单一视角偏差
 * - 多轮辩论让双方充分论证
 * - Judge 裁决模式对应 Python 版 DebateAgent
 * - temperature=0.5 在创造性和一致性之间取得平衡
 */
@Component("debateAgent")
public class DebateAgent implements TradingAgent {

    private static final Logger log = LoggerFactory.getLogger(DebateAgent.class);

    private static final int MAX_DEBATE_ROUNDS = 2;

    private static final String BULL_SYSTEM_PROMPT = """
        你是一位坚定的看多分析师(Bull)。你的任务是基于以下分析数据，尽全力为"买入"找理由。
        即使数据不完美，也要挖掘正面因素。但不要编造数据。

        请输出JSON:
        {"arguments": ["论点1", "论点2", "论点3"], "confidence": <0-1的看多信心>}
        """;

    private static final String BEAR_SYSTEM_PROMPT = """
        你是一位谨慎的看空分析师(Bear)。你的任务是基于以下分析数据，尽全力为"卖出/不买"找理由。
        找出风险点和被忽视的负面因素。但不要编造数据。

        请输出JSON:
        {"arguments": ["论点1", "论点2", "论点3"], "confidence": <0-1的看空信心>}
        """;

    private static final String JUDGE_SYSTEM_PROMPT = """
        你是一位中立的投资决策裁判。你刚刚听完了Bull方和Bear方的辩论。

        Bull方论点: %s
        Bear方论点: %s

        基于双方论点和原始分析数据，做出最终裁决。

        请输出JSON:
        {"final_signal": "<BUY/SELL/HOLD>", "confidence": <0-1的决策信心>, "reasoning": "<200字以内的综合裁决理由>", "recommended_action": "<具体建议>", "target_position_pct": <建议仓位百分比，0-1>}
        """;

    private final ChatClient chatClient;
    private final ObjectMapper objectMapper;

    public DebateAgent(ChatClient.Builder builder) {
        this.chatClient = builder.build();
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public String name() { return "debate"; }

    @Override
    public void process(TradingState state) {
        List<AnalysisResult> analyses = state.getAnalyses();

        try {
            String analysisSummary = buildAnalysisSummary(analyses);

            // Track arguments across rounds
            List<String> bullArgs = new ArrayList<>();
            List<String> bearArgs = new ArrayList<>();

            // Debate rounds
            for (int round = 0; round < MAX_DEBATE_ROUNDS; round++) {
                // Bull argues
                String bullPrompt = buildBullPrompt(analysisSummary, bearArgs);
                String bullResponse = callLLM(BULL_SYSTEM_PROMPT, bullPrompt, 0.5);
                BullBearResult bullResult = parseBullBear(bullResponse);
                bullArgs.addAll(bullResult.arguments);

                // Bear rebuts
                String bearPrompt = buildBearPrompt(analysisSummary, bullArgs);
                String bearResponse = callLLM(BEAR_SYSTEM_PROMPT, bearPrompt, 0.5);
                BullBearResult bearResult = parseBullBear(bearResponse);
                bearArgs.addAll(bearResult.arguments);
            }

            // Judge renders verdict
            String judgePrompt = String.format(JUDGE_SYSTEM_PROMPT,
                String.join("; ", bullArgs),
                String.join("; ", bearArgs)
            );
            String judgeResponse = callLLM(
                "你是一位中立的投资决策裁判。",
                judgePrompt + "\n\n原始分析数据:\n" + analysisSummary,
                0.3
            );

            DebateResult result = parseJudgeResult(judgeResponse, bullArgs, bearArgs);
            state.setDebateResult(result);

        } catch (Exception e) {
            log.warn("Debate failed: {}", e.getMessage());
            state.setDebateResult(new DebateResult(
                List.of(), List.of(),
                "HOLD", 0.3, "辩论异常: " + e.getMessage(),
                "建议持有观望", 0.0
            ));
        }
    }

    private String callLLM(String systemPrompt, String userPrompt, double temperature) {
        return chatClient.prompt()
            .system(systemPrompt)
            .user(userPrompt)
            .options(org.springframework.ai.chat.prompt.ChatOptions.builder()
                .temperature(temperature).build())
            .call()
            .content();
    }

    private String buildAnalysisSummary(List<AnalysisResult> analyses) {
        return analyses.stream()
            .map(a -> String.format("[%s] 评分=%.1f, 信号=%s, 理由=%s",
                a.agent(), a.score(), a.signal(), a.reasoning()))
            .collect(Collectors.joining("\n"));
    }

    private String buildBullPrompt(String analysisSummary, List<String> bearArgs) {
        StringBuilder sb = new StringBuilder();
        sb.append("原始分析数据:\n").append(analysisSummary);
        if (!bearArgs.isEmpty()) {
            sb.append("\n\nBear方上一轮论点:\n");
            for (int i = 0; i < bearArgs.size(); i++) {
                sb.append(i + 1).append(". ").append(bearArgs.get(i)).append("\n");
            }
            sb.append("\n请针对Bear方的论点进行反驳。");
        }
        return sb.toString();
    }

    private String buildBearPrompt(String analysisSummary, List<String> bullArgs) {
        StringBuilder sb = new StringBuilder();
        sb.append("原始分析数据:\n").append(analysisSummary);
        if (!bullArgs.isEmpty()) {
            sb.append("\n\nBull方上一轮论点:\n");
            for (int i = 0; i < bullArgs.size(); i++) {
                sb.append(i + 1).append(". ").append(bullArgs.get(i)).append("\n");
            }
            sb.append("\n请针对Bull方的论点进行反驳。");
        }
        return sb.toString();
    }

    private BullBearResult parseBullBear(String response) {
        try {
            String json = extractJson(response);
            JsonNode root = objectMapper.readTree(json);

            List<String> arguments = new ArrayList<>();
            JsonNode argsNode = root.path("arguments");
            if (argsNode.isArray()) {
                for (JsonNode arg : argsNode) {
                    arguments.add(arg.asText(""));
                }
            }

            double confidence = root.path("confidence").asDouble(0.5);
            return new BullBearResult(arguments, confidence);
        } catch (Exception e) {
            log.warn("Failed to parse Bull/Bear response: {}", e.getMessage());
            return new BullBearResult(List.of("解析失败"), 0.5);
        }
    }

    private DebateResult parseJudgeResult(String response, List<String> bullArgs, List<String> bearArgs) {
        try {
            String json = extractJson(response);
            JsonNode root = objectMapper.readTree(json);

            String finalSignal = root.path("final_signal").asText("HOLD");
            double confidence = root.path("confidence").asDouble(0.3);
            String reasoning = root.path("reasoning").asText("");
            String recommendedAction = root.path("recommended_action").asText("建议观望");
            double targetPositionPct = root.path("target_position_pct").asDouble(0.0);

            // Normalize signal
            finalSignal = normalizeSignal(finalSignal);

            // Clamp values
            confidence = Math.max(0.0, Math.min(1.0, confidence));
            targetPositionPct = Math.max(0.0, Math.min(1.0, targetPositionPct));

            return new DebateResult(bullArgs, bearArgs, finalSignal, confidence,
                reasoning, recommendedAction, targetPositionPct);
        } catch (Exception e) {
            log.warn("Failed to parse Judge response: {}", e.getMessage());
            return new DebateResult(bullArgs, bearArgs, "HOLD", 0.3,
                "裁判解析失败: " + e.getMessage(), "建议持有观望", 0.0);
        }
    }

    private String extractJson(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    private String normalizeSignal(String signal) {
        if (signal == null) return "HOLD";
        String upper = signal.toUpperCase().trim();
        if (upper.contains("BUY")) return "BUY";
        if (upper.contains("SELL")) return "SELL";
        return "HOLD";
    }

    private record BullBearResult(List<String> arguments, double confidence) {}
}
