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

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 市场情绪分析Agent - 基于新闻标题评估市场情绪
 *
 * 面试要点：
 * - LLM 天然适合情感分析任务
 * - 新闻数据通过 MarketDataProvider 获取，保证数据真实性
 * - Fallback 策略确保系统鲁棒性
 */
@Component
public class SentimentAgent implements TradingAgent {

    private static final Logger log = LoggerFactory.getLogger(SentimentAgent.class);

    private static final String SYSTEM_PROMPT = """
        你是一位市场情绪分析专家。你的任务是基于新闻情绪、机构持仓和分析师评级，评估市场对该股票的情绪状态。

        评分标准 (1-10分):
        - 新闻情绪: 极度正面(>0.5)(+2), 正面(0.1-0.5)(+1), 中性(-0.1-0.1)(0), 负面(<-0.1)(-1), 极度负面(<-0.5)(-2)
        - 机构持仓: 增持(+2), 不变(0), 减持(-2)
        - 分析师评级: 强烈买入(+2), 买入(+1), 持有(0), 卖出(-1), 强烈卖出(-2)

        请输出JSON格式:
        {"score": <1-10的综合评分>, "signal": "<BUY/SELL/HOLD>", "reasoning": "<100字以内的情绪分析理由>"}
        """;

    private final ChatClient chatClient;
    private final MarketDataProvider marketData;
    private final ObjectMapper objectMapper;

    public SentimentAgent(ChatClient.Builder builder, MarketDataProvider marketData) {
        this.chatClient = builder.build();
        this.marketData = marketData;
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public String name() { return "sentiment"; }

    @Override
    public void process(TradingState state) {
        String ticker = state.getTicker();

        try {
            List<String> news = marketData.getNews(ticker);

            if (news.isEmpty()) {
                log.warn("No news found for {}, using fallback", ticker);
                state.addAnalysis(new AnalysisResult(name(), ticker, 5.0, "HOLD", "无法获取新闻数据"));
                return;
            }

            // Limit to 20 headlines
            List<String> headlines = news.stream().limit(20).collect(Collectors.toList());

            String newsFormatted = IntStream.range(0, headlines.size())
                .mapToObj(i -> (i + 1) + ". " + headlines.get(i))
                .collect(Collectors.joining("\n"));

            String userPrompt = """
                请分析 %s 的市场情绪数据:

                新闻标题数量: %d
                新闻标题:
                %s

                请基于以上新闻标题，评估市场对该股票的情绪状态。
                注意分析新闻的整体倾向性（正面/负面/中性），以及是否有重大利好或利空消息。
                """.formatted(ticker, headlines.size(), newsFormatted);

            String response = chatClient.prompt()
                .system(SYSTEM_PROMPT)
                .user(userPrompt)
                .call()
                .content();

            AnalysisResult result = parseResponse(response, ticker);
            state.addAnalysis(result);

        } catch (Exception e) {
            log.warn("Sentiment analysis failed for {}: {}", ticker, e.getMessage());
            state.addAnalysis(new AnalysisResult(name(), ticker, 5.0, "HOLD", "情绪分析异常: " + e.getMessage()));
        }
    }

    private AnalysisResult parseResponse(String response, String ticker) {
        try {
            String json = extractJson(response);
            JsonNode root = objectMapper.readTree(json);

            double score = root.path("score").asDouble(5.0);
            String signal = root.path("signal").asText("HOLD");
            String reasoning = root.path("reasoning").asText("");

            score = Math.max(1.0, Math.min(10.0, score));
            signal = normalizeSignal(signal);

            return new AnalysisResult(name(), ticker, score, signal, reasoning);
        } catch (Exception e) {
            log.warn("Failed to parse sentiment LLM response for {}: {}", ticker, e.getMessage());
            return new AnalysisResult(name(), ticker, 5.0, "HOLD", "无法解析情绪分析结果: " + e.getMessage());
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
}
