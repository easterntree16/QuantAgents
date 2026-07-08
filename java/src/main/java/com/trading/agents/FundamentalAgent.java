package com.trading.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.model.AnalysisResult;
import com.trading.model.TradingState;
import com.trading.tools.MarketDataProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 基本面分析Agent - Java实现
 *
 * 通过 MarketDataProvider 获取真实财务数据，构建结构化 Prompt，
 * 使用 Jackson 解析 LLM 返回的 JSON 结果。
 *
 * 面试要点：
 * - Spring AI ChatClient 统一了LLM调用接口
 * - @Component + 构造器注入：Spring DI最佳实践
 * - MarketDataProvider 提供实时市场数据，避免幻觉
 * - Jackson ObjectMapper 安全解析 JSON（替代手动字符串截取）
 */
@Component
public class FundamentalAgent implements TradingAgent {

    private static final Logger log = LoggerFactory.getLogger(FundamentalAgent.class);

    private static final String SYSTEM_PROMPT = """
        你是一位资深的基本面分析师。你的任务是基于以下财务指标，给出股票的基本面评分和投资建议。

        评分标准 (1-10分):
        - PE ratio: <15优秀(+2), 15-25正常(+1), >25偏高(-1)
        - PB ratio: <1.5优秀(+2), 1.5-3正常(+1), >3偏高(-1)
        - ROE: >20%%优秀(+2), 10-20%%良好(+1), <10%%一般(-1)
        - Revenue Growth: >20%%高增长(+2), 5-20%%稳健(+1), <5%%缓慢(-1)
        - Profit Margin: >20%%优秀(+2), 10-20%%良好(+1), <10%%较弱(-1)
        - Debt/Equity: <0.5低杠杆(+1), 0.5-1适中(0), >1高杠杆(-1)
        - Free Cash Flow: 正值(+1), 负值(-1)

        请输出JSON格式:
        {"score": <1-10的综合评分>, "signal": "<BUY/SELL/HOLD>", "reasoning": "<100字以内的分析理由>"}
        """;

    private final ChatClient chatClient;
    private final MarketDataProvider marketData;
    private final ObjectMapper objectMapper;

    public FundamentalAgent(ChatClient.Builder builder, MarketDataProvider marketData) {
        this.chatClient = builder.build();
        this.marketData = marketData;
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public String name() { return "fundamental"; }

    @Override
    public void process(TradingState state) {
        String ticker = state.getTicker();
        Map<String, Object> info = marketData.getStockInfo(ticker);

        String userPrompt = buildUserPrompt(ticker, info);

        String response = chatClient.prompt()
            .system(SYSTEM_PROMPT)
            .user(userPrompt)
            .call()
            .content();

        AnalysisResult result = parseResponse(response, ticker);
        state.addAnalysis(result);
    }

    private String buildUserPrompt(String ticker, Map<String, Object> info) {
        return """
            请分析 %s 的基本面数据:

            - 当前价格: %s
            - PE Ratio: %s
            - PB Ratio: %s
            - ROE: %s
            - 营收增长率: %s
            - 利润率: %s
            - 债务/权益比: %s
            - 自由现金流: %s
            - 市值: %s
            - 行业板块: %s
            - 细分行业: %s
            """.formatted(
                ticker,
                formatValue(info.get("current_price")),
                formatValue(info.get("pe_ratio")),
                formatValue(info.get("pb_ratio")),
                formatPercent(info.get("roe")),
                formatPercent(info.get("revenue_growth")),
                formatPercent(info.get("profit_margin")),
                formatValue(info.get("debt_to_equity")),
                formatCashFlow(info.get("free_cash_flow")),
                formatMarketCap(info.get("market_cap")),
                info.getOrDefault("sector", "N/A"),
                info.getOrDefault("industry", "N/A")
            );
    }

    private AnalysisResult parseResponse(String response, String ticker) {
        try {
            // 提取 JSON 子串（LLM 可能在 JSON 前后添加说明文字）
            String json = extractJson(response);
            JsonNode root = objectMapper.readTree(json);

            double score = root.path("score").asDouble(5.0);
            String signal = root.path("signal").asText("HOLD");
            String reasoning = root.path("reasoning").asText("");

            // 归一化评分到 1-10 范围
            score = Math.max(1.0, Math.min(10.0, score));

            // 规范化信号
            signal = normalizeSignal(signal);

            return new AnalysisResult(name(), ticker, score, signal, reasoning);
        } catch (Exception e) {
            log.warn("Failed to parse LLM response for {}: {}", ticker, e.getMessage());
            return new AnalysisResult(name(), ticker, 5.0, "HOLD", "无法解析分析结果: " + e.getMessage());
        }
    }

    /**
     * 从 LLM 响应中提取 JSON 对象
     */
    private String extractJson(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    /**
     * 规范化信号为 BUY/SELL/HOLD
     */
    private String normalizeSignal(String signal) {
        if (signal == null) return "HOLD";
        String upper = signal.toUpperCase().trim();
        if (upper.contains("BUY")) return "BUY";
        if (upper.contains("SELL")) return "SELL";
        return "HOLD";
    }

    // --- 格式化辅助方法 ---

    private String formatValue(Object value) {
        if (value == null) return "N/A";
        if (value instanceof Double d && Double.isNaN(d)) return "N/A";
        if (value instanceof Number n) {
            return String.format("%.2f", n.doubleValue());
        }
        return value.toString();
    }

    private String formatPercent(Object value) {
        if (value == null) return "N/A";
        if (value instanceof Double d && Double.isNaN(d)) return "N/A";
        if (value instanceof Number n) {
            return String.format("%.2f%%", n.doubleValue() * 100);
        }
        return value.toString();
    }

    private String formatCashFlow(Object value) {
        if (value == null) return "N/A";
        if (value instanceof Double d && Double.isNaN(d)) return "N/A";
        if (value instanceof Number n) {
            double v = n.doubleValue();
            if (Math.abs(v) >= 1e9) return String.format("%.2fB", v / 1e9);
            if (Math.abs(v) >= 1e6) return String.format("%.2fM", v / 1e6);
            return String.format("%.0f", v);
        }
        return value.toString();
    }

    private String formatMarketCap(Object value) {
        return formatCashFlow(value);
    }
}
