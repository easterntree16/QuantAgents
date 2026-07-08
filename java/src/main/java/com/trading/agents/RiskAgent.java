package com.trading.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.config.TradingConfig;
import com.trading.model.DebateResult;
import com.trading.model.RiskAssessment;
import com.trading.model.TradingState;
import com.trading.tools.MarketDataProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 风控Agent - 双层风控（硬规则 + LLM软规则）
 *
 * 面试要点：
 * - 硬规则：确定性代码逻辑，不可被LLM绕过（关键安全设计！）
 * - 软规则：LLM补充判断，识别未量化的风险
 * - VaR (Value at Risk) 使用历史模拟法
 * - 即使硬规则通过，风控官仍可否决交易
 */
@Component("riskAgent")
public class RiskAgent implements TradingAgent {

    private static final Logger log = LoggerFactory.getLogger(RiskAgent.class);

    private static final String SOFT_RULE_SYSTEM_PROMPT = """
        你是一位严格的风控官。你已经看到了辩论结果和硬规则检查结果。
        你的任务是做最终的风控判断。

        即使硬规则都通过了，如果你认为存在未被量化的风险，你仍然可以建议降低仓位或否决交易。
        你是最后一道防线。

        请输出JSON:
        {"approved": <true/false>, "adjusted_position_pct": <调整后的建议仓位，0-1>, "soft_warnings": ["警告1", "警告2"], "reasoning": "<100字以内的风控判断理由>"}
        """;

    private final ChatClient chatClient;
    private final MarketDataProvider marketData;
    private final TradingConfig config;
    private final ObjectMapper objectMapper;

    public RiskAgent(ChatClient.Builder builder, MarketDataProvider marketData, TradingConfig config) {
        this.chatClient = builder.build();
        this.marketData = marketData;
        this.config = config;
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public String name() { return "risk"; }

    @Override
    public void process(TradingState state) {
        String ticker = state.getTicker();
        DebateResult debate = state.getDebateResult();

        try {
            double currentPrice = marketData.getCurrentPrice(ticker);

            // --- Layer 1: Hard Rules (deterministic, no LLM) ---
            List<String> hardViolations = checkHardRules(ticker, debate, currentPrice);

            if (!hardViolations.isEmpty()) {
                log.warn("Hard rule violations for {}: {}", ticker, hardViolations);
                state.setRiskAssessment(new RiskAssessment(
                    false, 9.0, 0.0,
                    hardViolations, List.of(),
                    0.0,
                    currentPrice * (1 - config.getStopLossPct()),
                    currentPrice * (1 + config.getTakeProfitPct()),
                    "硬规则违反，交易被否决"
                ));
                return;
            }

            // --- Layer 2: Soft Rules (LLM-based) ---
            double var95 = computeVaR95(ticker);

            String softPrompt = buildSoftRulePrompt(ticker, debate, var95, currentPrice);
            String response = chatClient.prompt()
                .system(SOFT_RULE_SYSTEM_PROMPT)
                .user(softPrompt)
                .options(org.springframework.ai.chat.prompt.ChatOptions.builder()
                    .temperature(0.1).build())
                .call()
                .content();

            RiskAssessment result = parseSoftRuleResult(response, ticker, var95, currentPrice, hardViolations);
            state.setRiskAssessment(result);

        } catch (Exception e) {
            log.warn("Risk assessment failed for {}: {}", ticker, e.getMessage());
            state.setRiskAssessment(new RiskAssessment(
                false, 9.0, 0.0,
                List.of(), List.of("风控评估异常: " + e.getMessage()),
                0.0, 0.0, 0.0,
                "风控评估异常，保守否决"
            ));
        }
    }

    private List<String> checkHardRules(String ticker, DebateResult debate, double currentPrice) {
        List<String> violations = new ArrayList<>();

        if (debate == null) {
            violations.add("辩论结果缺失");
            return violations;
        }

        double positionPct = debate.targetPositionPct();

        // Rule 1: Position size limit
        if (positionPct > config.getMaxPositionSize()) {
            violations.add(String.format("建议仓位 %.1f%% 超过最大限制 %.1f%%",
                positionPct * 100, config.getMaxPositionSize() * 100));
        }

        // Rule 2: Portfolio drawdown limit (simplified check)
        // In a real system, this would track actual portfolio value history
        // For now, we check if the debate confidence is very low with a BUY signal
        if ("BUY".equals(debate.finalSignal()) && debate.confidence() < 0.3) {
            violations.add(String.format("买入信号置信度过低 %.1f%% < 30%%", debate.confidence() * 100));
        }

        // Rule 3: VaR check (will be computed in soft rules if hard rules pass)
        // Simplified: if we have history data, do a quick VaR check
        if (currentPrice > 0) {
            double quickVaR = computeVaR95(ticker);
            if (quickVaR * positionPct > config.getMaxPortfolioRisk()) {
                violations.add(String.format("VaR(95%%) * 仓位 = %.4f > 最大组合风险 %.4f",
                    quickVaR * positionPct, config.getMaxPortfolioRisk()));
            }
        }

        return violations;
    }

    /**
     * Compute 95% VaR using historical simulation (5th percentile of daily returns)
     */
    private double computeVaR95(String ticker) {
        try {
            List<Map<String, Object>> history = marketData.getHistory(ticker, "1y");
            if (history.size() < 30) {
                log.warn("Insufficient history for VaR calculation for {}", ticker);
                return 0.03; // Conservative default 3%
            }

            // Extract closes
            double[] closes = history.stream()
                .mapToDouble(row -> {
                    Object val = row.get("close");
                    return val instanceof Number ? ((Number) val).doubleValue() : 0.0;
                })
                .toArray();

            // Compute daily returns
            double[] returns = new double[closes.length - 1];
            for (int i = 1; i < closes.length; i++) {
                returns[i - 1] = (closes[i] - closes[i - 1]) / closes[i - 1];
            }

            // Sort returns
            java.util.Arrays.sort(returns);

            // 5th percentile (VaR 95%)
            int index = (int) Math.ceil(returns.length * 0.05) - 1;
            index = Math.max(0, Math.min(index, returns.length - 1));

            return Math.abs(returns[index]);
        } catch (Exception e) {
            log.warn("VaR calculation failed for {}: {}", ticker, e.getMessage());
            return 0.03; // Conservative default
        }
    }

    private String buildSoftRulePrompt(String ticker, DebateResult debate, double var95, double currentPrice) {
        StringBuilder sb = new StringBuilder();
        sb.append("股票: ").append(ticker).append("\n");
        sb.append("当前价格: ").append(String.format("%.2f", currentPrice)).append("\n\n");

        sb.append("=== 辩论结果 ===\n");
        if (debate != null) {
            sb.append("最终信号: ").append(debate.finalSignal()).append("\n");
            sb.append("置信度: ").append(String.format("%.1f%%", debate.confidence() * 100)).append("\n");
            sb.append("建议仓位: ").append(String.format("%.1f%%", debate.targetPositionPct() * 100)).append("\n");
            sb.append("裁决理由: ").append(debate.reasoning()).append("\n");
            sb.append("建议操作: ").append(debate.recommendedAction()).append("\n\n");

            if (!debate.bullArguments().isEmpty()) {
                sb.append("Bull论点:\n");
                for (int i = 0; i < debate.bullArguments().size(); i++) {
                    sb.append(i + 1).append(". ").append(debate.bullArguments().get(i)).append("\n");
                }
            }
            if (!debate.bearArguments().isEmpty()) {
                sb.append("Bear论点:\n");
                for (int i = 0; i < debate.bearArguments().size(); i++) {
                    sb.append(i + 1).append(". ").append(debate.bearArguments().get(i)).append("\n");
                }
            }
        } else {
            sb.append("辩论结果缺失\n");
        }

        sb.append("\n=== 硬规则检查 ===\n");
        sb.append("所有硬规则通过\n\n");

        sb.append("=== 风险指标 ===\n");
        sb.append("VaR(95%): ").append(String.format("%.4f%%", var95 * 100)).append("\n");
        sb.append("最大仓位限制: ").append(String.format("%.1f%%", config.getMaxPositionSize() * 100)).append("\n");
        sb.append("止损比例: ").append(String.format("%.1f%%", config.getStopLossPct() * 100)).append("\n");
        sb.append("止盈比例: ").append(String.format("%.1f%%", config.getTakeProfitPct() * 100)).append("\n");

        return sb.toString();
    }

    private RiskAssessment parseSoftRuleResult(String response, String ticker, double var95,
                                                double currentPrice, List<String> hardViolations) {
        try {
            String json = extractJson(response);
            JsonNode root = objectMapper.readTree(json);

            boolean approved = root.path("approved").asBoolean(false);
            double adjustedPositionPct = root.path("adjusted_position_pct").asDouble(0.0);
            String reasoning = root.path("reasoning").asText("");

            // Extract soft warnings
            List<String> softWarnings = new ArrayList<>();
            JsonNode warningsNode = root.path("soft_warnings");
            if (warningsNode.isArray()) {
                for (JsonNode w : warningsNode) {
                    softWarnings.add(w.asText(""));
                }
            }

            // Cap position at max allowed
            adjustedPositionPct = Math.min(adjustedPositionPct, config.getMaxPositionSize());
            adjustedPositionPct = Math.max(0.0, adjustedPositionPct);

            // Compute stop loss and take profit
            double stopLoss = currentPrice * (1 - config.getStopLossPct());
            double takeProfit = currentPrice * (1 + config.getTakeProfitPct());

            // Compute risk score based on violations and warnings
            double riskScore = computeRiskScore(hardViolations, softWarnings, var95);

            return new RiskAssessment(
                approved, riskScore, var95,
                hardViolations, softWarnings,
                adjustedPositionPct,
                stopLoss, takeProfit,
                reasoning
            );
        } catch (Exception e) {
            log.warn("Failed to parse soft rule response for {}: {}", ticker, e.getMessage());
            // Conservative: reject
            double stopLoss = currentPrice * (1 - config.getStopLossPct());
            double takeProfit = currentPrice * (1 + config.getTakeProfitPct());
            return new RiskAssessment(
                false, 9.0, var95,
                hardViolations, List.of("LLM风控解析失败"),
                0.0, stopLoss, takeProfit,
                "风控LLM响应解析失败，保守否决"
            );
        }
    }

    private double computeRiskScore(List<String> hardViolations, List<String> softWarnings, double var95) {
        double score = 1.0;
        score += hardViolations.size() * 3.0;
        score += softWarnings.size() * 1.0;
        score += var95 * 50; // Higher VaR = higher risk
        return Math.min(10.0, Math.max(1.0, score));
    }

    private String extractJson(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }
}
